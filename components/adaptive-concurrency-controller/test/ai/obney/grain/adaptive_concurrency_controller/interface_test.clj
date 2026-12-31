(ns ai.obney.grain.adaptive-concurrency-controller.interface-test
  (:require [ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
            [clojure.test :refer [deftest is]]))

;; AdaptiveConcurrency.SharedBound / PressureResponse
(deftest pressure-and-recovery
  (let [signal (atom :busy)
        c (acc/controller 4 #(deref signal))
        running? (constantly true)]
    (is (= (min 4 (+ 2 (.availableProcessors (Runtime/getRuntime)))) (acc/limit c)))
    (is (= 1 (acc/limit (acc/controller 1 (constantly :spare)))))
    (is (thrown? IllegalArgumentException (acc/controller 0 (constantly :busy))))
    (is (acc/acquire! c running?))
    (is (<= 1 (acc/limit c) 2))
    (acc/release! c)
    (reset! signal :spare)
    (let [reduced (acc/limit c)]
      (Thread/sleep 300)
      (is (= reduced (acc/limit c)))
      (dotimes [_ reduced] (is (acc/acquire! c running?)))
      (is (true? (deref (future (acc/acquire! c running?)) 1000 false)))
      (is (= (inc reduced) (acc/limit c)))
      (dotimes [_ (inc reduced)] (acc/release! c))
      ;; A fresh burst reverses growth even during the recovery interval.
      (reset! signal :busy)
      (is (acc/acquire! c running?))
      (is (<= (acc/limit c) reduced))
      (acc/release! c))))

(deftest pressure-does-not-revoke-or-replace-active-work
  (let [signal (atom :hold)
        observed (promise)
        c (acc/controller 2 #(do (when (= :busy @signal) (deliver observed true))
                                 @signal))
        running? (constantly true)]
    (dotimes [_ 2] (is (acc/acquire! c running?)))
    (reset! signal :busy)
    (let [pending (future (acc/acquire! c running?))]
      (is (deref observed 2000 false))
      (is (= :waiting (deref pending 100 :waiting)))
      (is (= 1 (acc/limit c)))
      (acc/release! c)
      (is (= :waiting (deref pending 100 :waiting)))
      (acc/release! c)
      (is (true? (deref pending 2000 false)))
      (acc/release! c))))

;; AdaptiveConcurrency.FairProgress
(deftest cancellation-and-failed-samples-do-not-leak-permits
  (let [c (acc/controller 1 #(throw (ex-info "unavailable" {})))
        running (atom true)
        acquire #(acc/acquire! c (fn [] @running))]
    (is (acquire))
    (let [waiting (future (acquire))]
      (is (= :blocked (deref waiting 100 :blocked)))
      (reset! running false)
      (is (false? (deref waiting 1000 :timeout))))
    (acc/release! c)
    (reset! running true)
    (is (true? (deref (future (acquire)) 1000 false)))
    (acc/release! c)))

(deftest waiters-keep-their-turn
  (let [c (acc/controller 1 (constantly :hold))
        order (atom [])
        cancelled (atom nil)
        start (fn [id]
                (let [entered (promise)
                      done (future
                             (when (acc/acquire! c #(do (deliver entered true) (not= id @cancelled)))
                               (try (swap! order conj id)
                                    (finally (acc/release! c)))))]
                  (is (deref entered 1000 false))
                  done))]
    (is (acc/acquire! c (constantly true)))
    (let [tasks (mapv start [0 1 :cancel 2 3])]
      (reset! cancelled :cancel)
      (is (nil? (deref (nth tasks 2) 2000 :timeout)))
      (acc/release! c)
      (doseq [task tasks] (is (not= :timeout (deref task 2000 :timeout))))
      (is (= [0 1 2 3] @order))
      (is (thrown? IllegalStateException (acc/release! c))))))

;; AdaptiveConcurrency.ApplicationOwnership
(deftest application-creates-independent-controllers-from-live-measurements
  (is (nil? (acc/from-source nil)))
  (let [free (atom 2)
        source {:capacity 2 :sample #(hash-map :free @free :waiting 0)}
        a (acc/from-source source)
        b (acc/from-source source)]
    (is (not (identical? a b)))
    (reset! free 0)
    (is (acc/acquire! a (constantly true)))
    (try
      (is (= 2 (acc/capacity a)))
      (is (= 1 (acc/limit a)))
      (is (= 2 (acc/limit b)))
      (finally (acc/release! a)))))
