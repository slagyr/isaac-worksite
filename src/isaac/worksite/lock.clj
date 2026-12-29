(ns isaac.worksite.lock
  "Durable leases, reservations and operator locks for named worksites.
   Files live under <root>/worksites/<encoded-member>.lock as EDN maps."
  (:require
    [clojure.edn :as edn]
    [isaac.foundation.cli.host :as host]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.logger :as log]
    [isaac.worksite.recovery :as recovery])
  (:import (java.io File)
           (java.nio.channels FileChannel)
           (java.nio.file CopyOption Files OpenOption StandardCopyOption StandardOpenOption)))

(defn- filesystem []
  (or (fs/instance)
      (throw (ex-info "worksite.lock requires :fs" {}))))

(defn lock-dir [root]
  (str root "/worksites"))

(defn lock-path [root name]
  (str (lock-dir root) "/" (java.net.URLEncoder/encode (str name) "UTF-8") ".lock"))

(defn- process-alive? [pid]
  (boolean
    (when (number? pid)
      (try
        (let [opt (java.lang.ProcessHandle/of (long pid))]
          (and (.isPresent opt) (.isAlive (.get opt))))
        (catch Exception _
          false)))))

(defonce ^:private live-owners* (atom #{}))

(defn current-pid []
  (.pid (java.lang.ProcessHandle/current)))

(defn current-owner []
  (str (current-pid) ":" (System/identityHashCode host/*host*)))

(defn- stamp []
  (let [owner (current-owner)]
    (swap! live-owners* conj owner)
    {:pid (current-pid) :owner owner}))

(defn- owner-alive? [record]
  (or (contains? @live-owners* (:owner record))
      (and (some? (:owner record))
           (not= (current-pid) (:pid record))
           (process-alive? (:pid record)))
      (and (nil? (:owner record))
           (process-alive? (:pid record)))))

(defn read-lock [root name]
  (let [fs*  (filesystem)
        path (lock-path root name)]
    (when (fs/exists? fs* path)
      (try
        (edn/read-string (fs/slurp fs* path))
        (catch Exception _
          nil)))))

(defn- write-lock! [root name record]
  (let [fs*  (filesystem)
        path (lock-path root name)]
    (fs/mkdirs fs* (lock-dir root))
    (fs/spit fs* path (pr-str record))
    record))

(defn- replace-claim!
  "Never truncate a published claim in place. If the process dies mid-write,
   the previous record must still locate the Agent marker or recovery record."
  [root name record]
  (let [fs*  (filesystem)
        path (lock-path root name)]
    (if (instance? isaac.foundation.fs.RealFs fs*)
      (let [tmp (str path ".tmp")]
        (try
          (fs/spit fs* tmp (pr-str record))
          (Files/move (.toPath (File. tmp)) (.toPath (File. path))
                      (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
          (finally (fs/delete fs* tmp))))
      (fs/spit fs* path (pr-str record)))))

(defn- delete-lock! [root name]
  (let [fs*  (filesystem)
        path (lock-path root name)]
    (when (fs/exists? fs* path)
      (fs/delete fs* path))
    nil))

(defn locked? [record]
  (boolean record))

(defn operator-lock? [record]
  (= :operator (:kind record)))

(defn turn-lock? [record]
  (= :turn (:kind record)))

(defn stale-turn-lock? [record]
  (and (turn-lock? record)
       (not (owner-alive? record))))

(defn lock-state [record]
  (cond
    (nil? record) :free
    (operator-lock? record) :operator
    (stale-turn-lock? record) :free
    (turn-lock? record) :turn
    (= :reserved (:kind record)) :reserved
    :else :locked))

(defonce ^:private guards* (atom {}))

(defn- guard [path]
  (or (get @guards* path)
      (get (swap! guards* #(if (contains? % path) % (assoc % path (java.util.concurrent.locks.ReentrantLock.)))) path)))

(defn- lock-content [root name]
  (let [fs* (filesystem)
        path (lock-path root name)]
    (when (fs/exists? fs* path)
      (fs/slurp fs* path))))

(defn- undo-written-lock! [root name before]
  (try
    ;; The guard excludes competing acquisitions. Compare raw bytes rather than
    ;; parsed EDN: an interrupted write may leave an unparseable fragment.
    (let [after (lock-content root name)]
      (when (not= before after)
        (if (nil? before)
          (delete-lock! root name)
          ;; A failed replacement may have truncated an older stale lease.
          ;; Restore the original bytes without using the failing fs/spit seam.
          (clojure.core/spit (lock-path root name) before))))
    (catch Exception cleanup
      (log/warn :worksite/cleanup-failed :worksite name :error (.getMessage cleanup)))))

(defn- with-file-guard [root name path busy wait? f]
  (let [file (File. (str path ".guard"))]
    (.mkdirs (.getParentFile file))
    (try
      (with-open [channel (FileChannel/open (.toPath file)
                           (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
        ;; Closing the channel also releases its file lock.
        (if (if wait? (.lock channel) (.tryLock channel))
          (let [before (lock-content root name)]
            (try (f)
                 (catch Exception e
                   (undo-written-lock! root name before)
                   (throw e))))
          busy))
      (catch Exception e
        (log/warn :worksite/guard-failed :worksite name :error (.getMessage e))
        busy))))

(defn- with-guard
  ([root name busy f] (with-guard root name busy false f))
  ([root name busy wait? f]
   (let [path  (lock-path root name)
         mutex (guard path)]
     (if (if wait? (do (.lock mutex) true) (.tryLock mutex))
       (try
         (if (instance? isaac.foundation.fs.RealFs (filesystem))
           (with-file-guard root name path busy wait? f)
           (f))
         (finally (.unlock mutex)))
       busy))))

(defn- member-lock-state [root record queue-locked?]
  (let [state (lock-state record)]
    (if (and (:resume-key record) (#{:free :reserved} state))
      (cond
        (recovery/marked? root record) :reserved
        (not queue-locked?) ::check-queue
        (recovery/queued? record) :reserved
        :else :free)
      state)))

(defn- with-member [root name busy f]
  (let [attempt (fn [queue-locked?]
                  (with-guard root name busy
                    #(let [record (read-lock root name)
                           state  (member-lock-state root record queue-locked?)]
                       (if (= ::check-queue state) state (f record state)))))
        result  (attempt false)]
    (if (= ::check-queue result)
      ;; Agent enqueues before clearing the marker. Recheck both under the
      ;; member guard, always taking the queue lock first to avoid inversion
      ;; when Agent already holds it. The common free/live paths never scan.
      (recovery/with-queue-lock root #(attempt true))
      result)))

(defn member-status [root name]
  (with-member root name {:state :locked}
    (fn [record state]
      (when (and (= :free state) (:resume-key record))
        (delete-lock! root name))
      {:state state :session (when (not= :free state) (:session record))})))

(defn- replace-lock! [root name existing record]
  (if (:resume-key existing)
    (replace-claim! root name record)
    (write-lock! root name record)))

(defn- log-reclaim! [name existing]
  (when (stale-turn-lock? existing)
    (log/info :worksite/stale-lock-stolen :worksite name :pid (:pid existing) :session (:session existing))))

(defn acquire-operator!
  "Atomically claim one free member for an operator."
  [root name]
  (with-member root name {:error :already-locked}
    (fn [existing state]
       (if (= :free state)
         (do (log-reclaim! name existing)
             (replace-lock! root name existing (merge {:kind :operator :holder "operator"
                                                      :at (str (java.time.Instant/now))} (stamp)))
             {:ok true})
         {:error :already-locked :lock existing}))))

(defn release-operator! [root name]
  (with-guard root name {:error :not-locked}
    #(if (operator-lock? (read-lock root name))
       (do (delete-lock! root name) {:ok true})
       {:error :not-locked})))

(defn steal-stale-turn! [root name]
  (with-member root name false
    (fn [existing state]
       (when (and (stale-turn-lock? existing) (= :free state))
         (log-reclaim! name existing)
         (delete-lock! root name)
         true))))

(defn- lease! [root name existing session resume-key recovering?]
  (let [token (str (random-uuid))]
    (log-reclaim! name existing)
    (replace-lock! root name existing (merge {:kind :turn :holder session :session session
                                             :resume-key resume-key :recovering? recovering? :token token
                                             :at (str (java.time.Instant/now))} (stamp)))
    {:ok true :token token :resume-key resume-key}))

(defn acquire-turn! [root name {:keys [session-key resume-key resumable?]}]
  (with-member root name {:error :already-locked}
    (fn [existing state]
       (case state
         :free (if resume-key
                 {:error :claim-ended}
                 (lease! root name existing session-key (when resumable? (recovery/new-key name)) false))
         :reserved (cond
                     (nil? resume-key) {:error :already-locked :lock existing}
                     (and (= resume-key (:resume-key existing)) (= session-key (:session existing)))
                     (lease! root name existing session-key resume-key true)
                     :else {:error :claim-ended})
         {:error :already-locked :lock existing}))))

(defn release-turn! [root name token]
  ;; Unlike admission, release must not skip a busy guard. Agent releases
  ;; each token once, so missing this cleanup could wedge a live process's lease.
  (with-guard root name nil true
    #(let [existing (read-lock root name)]
       (when (and token (turn-lock? existing) (= token (:token existing)))
         (let [resume-key  (:resume-key existing)
               suspension  (when resume-key (recovery/suspension root existing))]
           (if (and resume-key (or suspension (:recovering? existing) (stale-turn-lock? existing)))
             ;; Rollbacks and orphan release need no queue read here. Leave
             ;; the claim to be checked against durable state at next use.
             (replace-claim! root name (merge {:kind :reserved :session (:session existing) :resume-key resume-key}
                                             suspension))
             (delete-lock! root name)))))))
