(ns ai.obney.grain.adaptive-concurrency-controller.core)

(defn initial-limit []
  (+ 2 (.availableProcessors (Runtime/getRuntime))))

(defrecord Controller [capacity observe state])

(defn controller? [x]
  (instance? Controller x))

(defn controller [capacity observe]
  (when-not (pos-int? capacity)
    (throw (IllegalArgumentException. "Capacity must be a positive integer")))
  (->Controller capacity observe
                (atom {:active 0 :limit (min capacity (initial-limit))
                       :healthy-since (System/nanoTime)
                       :waiters clojure.lang.PersistentQueue/EMPTY :changed (promise)})))

(defn capacity [controller]
  (:capacity controller))

(defn limit [{:keys [state]}]
  (:limit @state))

(def ^:private interval-ns 250000000)

(defn- adjust [{:keys [active limit reduced healthy-since] :as state} capacity signal now]
  (cond
    (and (= :busy signal) (or (nil? reduced) (>= (- now reduced) interval-ns)))
    (assoc state :limit (max 1 (quot limit 2)) :reduced now :healthy-since now)

    (not= :spare signal) (assoc state :healthy-since now)

    (and (= active limit) (< limit capacity) (>= (- now healthy-since) interval-ns))
    (assoc state :limit (inc limit) :healthy-since now)

    :else state))

(defn- signal! [state key f]
  ;; Publish the next wakeup with the change, then wake readers of the old state.
  (let [changed (promise)
        [before _] (swap-vals! state #(-> % (update key f) (assoc :changed changed)))]
    (deliver (:changed before) true)))

(defn- leave [waiters ticket]
  (if (identical? ticket (peek waiters))
    (pop waiters)
    (into clojure.lang.PersistentQueue/EMPTY (remove #{ticket}) waiters)))

(defn- sample [observe]
  (try (observe) (catch Exception _ :hold)))

(defn acquire! [{:keys [capacity observe state]} running?]
  (let [ticket (Object.)]
    (swap! state update :waiters conj ticket)
    (try
      (loop []
        (if-not (running?)
          false
          (let [snapshot @state
                first? (identical? ticket (peek (:waiters snapshot)))
                ;; Only the head can admit work. Never sample inside a retryable swap.
                {:keys [active limit changed]}
                (if first?
                  (swap! state adjust capacity (sample observe) (System/nanoTime))
                  snapshot)]
            (if (and first? (< active limit))
              (do (swap! state update :active inc) true)
              (do (deref changed 50 nil) (recur))))))
      (finally
        (signal! state :waiters #(leave % ticket))))))

(defn- release-slot [active]
  (when (zero? active)
    (throw (IllegalStateException. "No active work to release")))
  (dec active))

(defn release! [{:keys [state]}]
  (signal! state :active release-slot)
  nil)

(defn pressure [free waiting]
  (cond
    (or (pos? waiting) (not (pos? free))) :busy
    (= 1 free) :hold
    :else :spare))

(defn from-source [{:keys [capacity sample] :as source}]
  (when source
    (when-not (ifn? sample)
      (throw (IllegalArgumentException. "A pressure source requires a sample function")))
    (controller capacity #(let [{:keys [free waiting]} (sample)]
                            (pressure free waiting)))))
