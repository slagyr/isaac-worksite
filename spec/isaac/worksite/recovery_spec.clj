(ns isaac.worksite.recovery-spec
  (:require
    [babashka.fs :as bfs]
    [isaac.agent.bridge.suspend :as suspend]
    [isaac.agent.resource-pool :as pool]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.turn.queue :as queue]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.foundation.nexus :as nexus]
    [isaac.worksite.lock :as lock]
    [isaac.worksite.pool :as sut]
    [speclj.core :refer :all]))

(def ROOT "/isaac-state")
(def CHART "/decks/chart")
(def GALLEY "/decks/galley")
(def HARBOR {:session-key "harbor"})
(def JETTY {:session-key "jetty"})

(defn- worksite [& members] (sut/worksite {:members members}))
(defn- cwd [lease] (get-in lease [:bindings :session/cwd]))
(defn- resume-ctx [lease] (assoc HARBOR :resume-key (:resume-key lease)))
(defn- make-marker! [ss lease]
  (store/record-turn-marker! ss "harbor" {:source :cli :started-at 0
                                         :leases [(assoc (select-keys lease [:resume-key :release-id]) :pool "decks")]}))

(defn- suspend-marker! [ss lease]
  (make-marker! ss lease)
  (store/record-turn-marker! ss "harbor" (assoc (store/get-turn-marker ss "harbor") :suspended true)))

(describe "worksite recovery"
  (around [example]
    (log/capture-logs (example)))

  (it "protects a dead process's directory using its durable marker before the boot scan"
    (let [root (str (bfs/create-temp-dir {:prefix "worksite-recovery-"}))
          filesystem (fs/real-fs)]
      (try
        (let [lease (nexus/-with-nexus {:fs filesystem :root root}
                      (let [ss (store/create root)
                            lease (pool/try-acquire (worksite CHART) HARBOR)]
                        (store/open-session! ss "harbor" {:crew "keeper"})
                        (make-marker! ss lease)
                        ;; Model the persisted lock of a dead process (no live owner or registered store).
                        (fs/spit filesystem (lock/lock-path root CHART)
                                 (pr-str (-> (lock/read-lock root CHART) (dissoc :owner) (assoc :pid -1))))
                        lease))]
          (nexus/-with-nexus {:fs (fs/real-fs) :root root}
            (let [p (worksite CHART)]
              (should= :busy (pool/try-acquire p JETTY))
              (should= :busy (pool/try-acquire p HARBOR))
              (pool/release! p lease) ; orphan release, still before marker-to-queue handoff
              (should= :busy (pool/try-acquire p JETTY))
              (should= CHART (cwd (pool/try-acquire p (resume-ctx lease)))))))
        (finally (bfs/delete-tree root)))))

  (context "with a session store"
    (with ss (store/create ROOT :memory))
    (around [example]
      (nexus/-with-nexus {:root ROOT :fs (fs/mem-fs) :sessions {:store @ss}}
        (binding [queue/*root* ROOT] (example))))

    (it "reclaims a dead owner's directory if the marker names a different claim"
      (let [p (worksite CHART)
            lease (pool/try-acquire p HARBOR)]
        (make-marker! @ss (assoc-in lease [:resume-key :claim] (random-uuid)))
        (fs/spit (fs/instance) (lock/lock-path ROOT CHART)
                 (pr-str (-> (lock/read-lock ROOT CHART) (dissoc :owner) (assoc :pid -1))))
        (should= CHART (cwd (pool/try-acquire p JETTY)))))

    (it "holds a recovery while its member has a live lease, without taking another member"
      (let [p (worksite CHART GALLEY)
            lease (pool/try-acquire p HARBOR)]
        (make-marker! @ss lease)
        (should= :busy (pool/try-acquire p (resume-ctx lease)))
        (should= GALLEY (cwd (pool/try-acquire p JETTY)))))

    (it "does not bypass an operator lock by taking another member"
      (let [p (worksite CHART GALLEY)
            lease (pool/try-acquire p HARBOR)]
        (pool/release! p lease)
        (should (:ok (lock/acquire-operator! ROOT CHART)))
        (should= :busy (pool/try-acquire p (resume-ctx lease)))
        (should= GALLEY (cwd (pool/try-acquire p JETTY)))))

    (it "refuses malformed, removed and unknown claims permanently"
      (let [lease (pool/try-acquire (worksite CHART) HARBOR)
            p (worksite GALLEY)
            bad-key (pool/try-acquire p (assoc HARBOR :resume-key nil))
            removed (pool/try-acquire p (resume-ctx lease))]
        (should= :unrecoverable (:error bad-key))
        (should-contain "key" (:message bad-key))
        (should= :unrecoverable (:error removed))
        (should-contain CHART (:message removed))
        (pool/release! (worksite CHART) lease)
        (let [unknown (pool/try-acquire (worksite CHART) (resume-ctx lease))]
          (should= :unrecoverable (:error unknown))
          (should-contain CHART (:message unknown)))
        (should= GALLEY (cwd (pool/try-acquire p JETTY)))))

    (it "keeps a queued claim through retries and subsequent interruptions, with a fresh release ID each time"
      (let [p (worksite CHART)
            lease (pool/try-acquire p HARBOR)
            key (:resume-key lease)]
        (suspend-marker! @ss lease)
        (pool/release! p lease)
        (should= :unrecoverable (:error (pool/try-acquire p (assoc JETTY :resume-key key))))
        (let [record (queue/enqueue! {:session "harbor" :origin {:kind :resume} :resume-keys {:decks key}})]
          (store/clear-turn-marker! @ss "harbor")
          (let [retry (pool/try-acquire p (resume-ctx lease))]
            (pool/release! p retry) ; a later pool was busy
            (should= :busy (pool/try-acquire p HARBOR))
            (let [resumed (pool/try-acquire p (resume-ctx lease))]
              (should= CHART (cwd resumed))
              (should= key (:resume-key resumed))
              (should= 3 (count (set (map :release-id [lease retry resumed]))))
              (pool/release! p lease)
              (pool/release! p retry)
              (should= :turn (lock/lock-state (lock/read-lock ROOT CHART)))
              (suspend-marker! @ss resumed)
              (queue/transition-turn! (:id record) #{:held} {:state :suspended})
              (pool/release! p resumed)
              (should= :busy (pool/try-acquire p JETTY))
              (let [again (pool/try-acquire p (resume-ctx resumed))]
                (should= key (:resume-key again))
                (should-not= (:release-id resumed) (:release-id again))
                (store/clear-turn-marker! @ss "harbor")
                (pool/release! p again)
                (should= CHART (cwd (pool/try-acquire p JETTY)))))))))

    (it "frees the lease on a normal exit before Agent clears its running marker"
      (let [p (worksite CHART)
            lease (pool/try-acquire p HARBOR)]
        (make-marker! @ss lease)
        (pool/release! p lease)
        (should= CHART (cwd (pool/try-acquire p JETTY)))))

    (it "reserves on clean shutdown even before Agent stamps the marker suspended"
      (let [p (worksite CHART)
            lease (pool/try-acquire p HARBOR)]
        (make-marker! @ss lease)
        (with-redefs [suspend/session-suspended? #{"harbor"}]
          (pool/release! p lease))
        (should= :busy (pool/try-acquire p JETTY))))

    (it "cleans up an ended claim so looking at a free member again does not scan turn history"
      (let [p (worksite CHART)
            lease (pool/try-acquire p HARBOR)]
        (pool/release! p lease)
        (should= :free (:state (lock/member-status ROOT CHART)))
        (with-redefs [queue/all-turns (fn [] (throw (ex-info "scanned turn history" {})))]
          (should= {:state :free :session nil} (lock/member-status ROOT CHART))
          (should= CHART (cwd (pool/try-acquire p JETTY))))))

    (it "does not let an operator overwrite a reservation, but permits a lock after abandonment"
      (let [p (worksite CHART)
            lease (pool/try-acquire p HARBOR)]
        (suspend-marker! @ss lease)
        (pool/release! p lease)
        (should= :already-locked (:error (lock/acquire-operator! ROOT CHART)))
        (store/clear-turn-marker! @ss "harbor")
        (should (:ok (lock/acquire-operator! ROOT CHART)))))

    (it "ignores cancelled markers and finished queue records"
      (let [p (worksite CHART)
            lease (pool/try-acquire p HARBOR)]
        (suspend-marker! @ss lease)
        (pool/release! p lease)
        (let [record (queue/enqueue! {:session "harbor" :origin {:kind :resume}
                                      :resume-keys {:decks (:resume-key lease)}})]
          (queue/transition-turn! (:id record) #{:held} {:state :finished :outcome :dropped})
          (should= :busy (pool/try-acquire p JETTY))
          (store/request-cancel! @ss "harbor")
          (should= CHART (cwd (pool/try-acquire p JETTY))))))
    )
  )
