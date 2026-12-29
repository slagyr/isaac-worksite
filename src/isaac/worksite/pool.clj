(ns isaac.worksite.pool
  "Named directory pool; resume keys select a claim, release IDs select one lease."
  (:require
    [clojure.string :as str]
    [isaac.agent.resource-pool :as pool]
    [isaac.foundation.config.loader :as loader]
    [isaac.foundation.config.root :as root]
    [isaac.foundation.nexus :as nexus]
    [isaac.worksite.lock :as lock]
    [isaac.worksite.recovery :as recovery]))

(defn- isaac-root []
  (or (nexus/get :root) (loader/root) (root/current-root) (root/default-root)))

(defn- unrecoverable [message]
  {:error :unrecoverable :message message})

(defn- acquire! [root member ctx]
  (let [{:keys [ok token resume-key error]} (lock/acquire-turn! root member (assoc ctx :resumable? true))]
    (cond
      ok {:bindings   {:session/cwd member}
          :release-id (str member "|" token)
          :resume-key resume-key}
      (= :claim-ended error) (unrecoverable (str "worksite recovery claim is no longer pending: " member))
      :else :busy)))

(defn- resume! [root members {:keys [resume-key] :as ctx}]
  (let [member (:member resume-key)]
    (cond
      (not (recovery/valid-key? resume-key)) (unrecoverable "invalid worksite resume key")
      (not (some #{member} members)) (unrecoverable (str "worksite member no longer configured: " member))
      :else (acquire! root member ctx))))

(defn worksite [{:keys [members]}]
  (reify pool/ResourcePool
    (try-acquire [_ ctx]
      (let [root (isaac-root)]
        (if (contains? ctx :resume-key)
          (resume! root members ctx)
          (or (some (fn [member]
                      (let [lease (acquire! root member ctx)]
                        (when (map? lease) lease)))
                    members)
              :busy))))
    (release! [_ receipt]
      (when-let [id (or (:release-id receipt) (:id receipt))]
        ;; The last separator also allows an ordinary '|' in the directory name.
        (when-let [separator (str/last-index-of id "|")]
          (lock/release-turn! (isaac-root) (subs id 0 separator) (subs id (inc separator))))))))
