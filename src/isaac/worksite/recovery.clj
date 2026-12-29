(ns isaac.worksite.recovery
  "Read Agent's evidence for a specific Worksite recovery claim."
  (:require
    [isaac.agent.bridge.suspend :as suspend]
    [isaac.agent.session.store.spi :as store]
    [isaac.agent.turn.queue :as queue]
    [isaac.foundation.config.loader :as loader]))

(defn new-key [member]
  {:member member :claim (random-uuid)})

(defn valid-key? [key]
  (and (map? key) (string? (:member key)) (uuid? (:claim key))))

(defn- session-store [root]
  (or (when (= root (loader/root)) (store/registered-store))
      (store/create root)))

(defn- marker-matches? [marker key]
  (and (not (true? (:cancelled marker)))
       (some #(= key (:resume-key %)) (:leases marker))))

(defn suspension
  "A local lease unwinds before Agent stamps (or clears) its turn marker.
   Preserve a suspension, not a completing turn's transient running marker."
  [root {:keys [session resume-key]}]
  (when session
    (let [ss       (session-store root)
          owner    (:turn-id (store/running-turn-entry ss session))
          marker   (store/get-turn-marker ss session)
          parking? (suspend/session-suspended? session)]
      (when (or (and (marker-matches? marker resume-key) (or parking? (store/parked-marker? marker)))
                (and (nil? marker) parking? owner))
        ;; A marker rewrite may briefly leave no file. Only the same running
        ;; owner can cover that gap, never another turn on the same session.
        {:running-claim owner}))))

(defn marked?
  [root {:keys [session resume-key running-claim]}]
  (when session
    (let [ss     (session-store root)
          marker (store/get-turn-marker ss session)]
      (or (marker-matches? marker resume-key)
          (and (nil? marker) running-claim (= running-claim (:turn-id (store/running-turn-entry ss session))))))))

(defn with-queue-lock [root f]
  (binding [queue/*root* root] (queue/with-turn-lock f)))

(defn queued?
  "Called with Agent's queue lock held, since turn records are rewritten in place."
  [{:keys [session resume-key]}]
  (when session
    (some (fn [record]
            (and (= session (:session record))
                 ;; A claimed recovery may die before replacing its marker.
                 (#{:queued :held :waiting-session :running} (:state record))
                 (some #{resume-key} (vals (:resume-keys record)))))
          (queue/all-turns))))
