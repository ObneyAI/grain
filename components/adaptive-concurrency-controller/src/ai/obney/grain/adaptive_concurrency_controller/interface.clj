(ns ai.obney.grain.adaptive-concurrency-controller.interface
  (:import [java.util ArrayDeque]))

(defn initial-limit []
  (+ 2 (.availableProcessors (Runtime/getRuntime))))

(defrecord Controller [capacity observe waiters state])

(defn controller? [x]
  (instance? Controller x))

(defn controller
  "Create once per resource and share across its background consumers.
   observe must be non-blocking. Return :busy to back off, :spare to allow
   growth, or :hold to keep the current limit."
  [capacity observe]
  (when-not (pos-int? capacity)
    (throw (IllegalArgumentException. "Capacity must be a positive integer")))
  (->Controller capacity observe (ArrayDeque.)
                (volatile! {:active 0 :limit (min capacity (initial-limit))
                            :healthy-since (System/nanoTime)})))

(defn limit [{:keys [state]}]
  (:limit @state))

(def ^:private interval-ns 250000000)

(defn- adjust [{:keys [capacity observe]} {:keys [active limit reduced healthy-since] :as state}]
  ;; Sample even during recovery. A fresh burst can reverse an increase
  ;; immediately, but one burst cannot repeatedly halve the limit at once.
  (let [now (System/nanoTime)
        signal (try (observe) (catch Exception _ :hold))]
    (cond
      (and (= :busy signal) (or (nil? reduced) (>= (- now reduced) interval-ns)))
      (assoc state :limit (max 1 (quot limit 2)) :reduced now :healthy-since now)

      (not= :spare signal) (assoc state :healthy-since now)

      (and (= active limit) (< limit capacity)
           (>= (- now healthy-since) interval-ns))
      (assoc state :limit (inc limit) :healthy-since now)

      :else state)))

(defn acquire!
  "Wait in arrival order. Returns false on cancellation. After a successful
   acquisition, call release! exactly once. running? must be non-blocking."
  [{:keys [^ArrayDeque waiters state] :as c} running?]
  (let [ticket (Object.)]
    (locking waiters
      (.add waiters ticket)
      (try
        (loop []
          (cond
            (not (running?)) false
            (and (identical? ticket (.peek waiters))
                 (let [{:keys [active limit]} (vswap! state #(adjust c %))]
                   (< active limit)))
            (do (vswap! state update :active inc) true)
            :else (do (.wait waiters 50) (recur))))
        (finally
          (.remove waiters ticket)
          (.notifyAll waiters))))))

(defn release! [{:keys [waiters state]}]
  (locking waiters
    (when (zero? (:active @state))
      (throw (IllegalStateException. "No active work to release")))
    (vswap! state update :active dec)
    (.notifyAll ^Object waiters)))

(defn pressure
  "Classify unused units and queued requests without consuming the resource."
  [free waiting]
  (cond
    (or (pos? waiting) (not (pos? free))) :busy
    (= 1 free) :hold
    :else :spare))

(defn from-source
  "Build one controller from live resource measurements. Returns nil if the
   resource does not expose measurements."
  [{:keys [capacity sample] :as source}]
  (when source
    (when-not (ifn? sample)
      (throw (IllegalArgumentException. "A pressure source requires a sample function")))
    (controller capacity #(let [{:keys [free waiting]} (sample)]
                            (pressure free waiting)))))
