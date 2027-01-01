(ns ai.obney.grain.adaptive-concurrency-controller.core)

(defn initial-limit []
  (+ 2 (.availableProcessors (Runtime/getRuntime))))

(defrecord Controller [capacity observe algorithm started-ns state])

(defn controller? [x]
  (instance? Controller x))

(def ^:private interval-ns 250000000)

(defn aimd
  [{:keys [limit reduced healthy-since] :or {healthy-since 0} :as state}
   {:keys [active capacity signal] now :elapsed-ns}]
  (cond
    (and (= :busy signal) (or (nil? reduced) (>= (- now reduced) interval-ns)))
    (assoc state :limit (max 1 (quot limit 2)) :reduced now :healthy-since now)

    (not= :spare signal) (assoc state :healthy-since now)

    (and (= active limit) (< limit capacity) (>= (- now healthy-since) interval-ns))
    (assoc state :limit (inc limit) :healthy-since now)

    :else state))

(defn controller
  ([capacity observe] (controller capacity observe aimd))
  ([capacity observe algorithm]
   (when-not (pos-int? capacity)
     (throw (IllegalArgumentException. "Capacity must be a positive integer")))
   (when-not (ifn? algorithm)
     (throw (IllegalArgumentException. "A concurrency algorithm must be callable")))
   (->Controller capacity observe algorithm (System/nanoTime)
                 (atom {:active 0 :decision {:limit (min capacity (initial-limit))}
                        :waiters clojure.lang.PersistentQueue/EMPTY :changed (promise)}))))

(defn capacity [controller]
  (:capacity controller))

(defn limit [{:keys [state]}]
  (:limit (:decision @state)))

(defn- adjust [{:keys [active decision] :as state} {:keys [capacity algorithm]} signal elapsed-ns]
  (let [next-decision (algorithm decision {:capacity capacity :active active
                                           :signal signal :elapsed-ns elapsed-ns})
        limit (:limit next-decision)]
    (when-not (and (map? next-decision) (pos-int? limit) (<= limit capacity))
      (throw (IllegalArgumentException. "Algorithm must return a map with :limit between 1 and capacity")))
    (assoc state :decision next-decision)))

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

(defn acquire! [{:keys [observe started-ns state] :as controller} running?]
  (let [ticket (Object.)]
    (swap! state update :waiters conj ticket)
    (try
      (loop []
        (if-not (running?)
          false
          (let [snapshot @state
                first? (identical? ticket (peek (:waiters snapshot)))
                ;; Only the head can admit work. Never sample inside a retryable swap.
                {:keys [active decision changed]}
                (if first?
                  (swap! state adjust controller (sample observe) (- (System/nanoTime) started-ns))
                  snapshot)]
            (if (and first? (< active (:limit decision)))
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

(defn from-source
  ([source] (from-source source aimd))
  ([{:keys [capacity sample] :as source} algorithm]
   (when source
     (when-not (ifn? sample)
       (throw (IllegalArgumentException. "A pressure source requires a sample function")))
     (controller capacity #(let [{:keys [free waiting]} (sample)]
                             (pressure free waiting))
                 algorithm))))
