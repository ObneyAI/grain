(ns ai.obney.grain.event-store-v3.write-retry-test
  (:require [clojure.test :refer :all]
            [ai.obney.grain.event-store-v3.interface.write-retry :as retry]
            [cognitect.anomalies :as anom])
  (:import [java.sql SQLException]))

;; Allium: WriteContention.SharedConfiguration
(deftest shared-policy-defaults-aliases-and-validation
  (is (= {:write-lock-timeout-ms 5000 :write-max-retries 3
          :write-retry-backoff-ms 100 :write-retry-max-backoff-ms 400}
         (retry/policy {})))
  (is (= 20 (:write-lock-timeout-ms (retry/policy {:busy-timeout-ms 20}))))
  (is (= 30 (:write-lock-timeout-ms (retry/policy {:busy-timeout-ms 20
                                                 :write-lock-timeout-ms 30}))))
  (is (= 30 (:write-lock-timeout-ms (retry/policy {:conn {:write-lock-timeout-ms 30}}))))
  (is (= 0 (:write-lock-timeout-ms (retry/policy {:conn {:busy-timeout-ms 0}} :sqlite))))
  (is (= 30 (:write-lock-timeout-ms (retry/policy {:busy-timeout-ms 0
                                                :write-lock-timeout-ms 30} :sqlite))))
  (doseq [backend [:postgres :in-memory]]
    (is (thrown? IllegalArgumentException (retry/policy {:busy-timeout-ms 0} backend))))
  (is (thrown? IllegalArgumentException
               (retry/policy {:busy-timeout-ms 0 :write-lock-timeout-ms 0} :sqlite)))
  (doseq [config [{:write-lock-timeout-ms 0} {:write-lock-timeout-ms -1}
                  {:write-max-retries -1} {:write-max-retries 1.5}
                  {:write-retry-backoff-ms nil} {:write-retry-max-backoff-ms -2}]]
    (is (thrown? IllegalArgumentException (retry/policy config))))
  (is (= {:database-file "db"} (retry/datasource-options
                                (merge retry/defaults
                                       {:database-file "db" :busy-timeout-ms 20})))))

;; Allium: WriteContention.BoundedRecovery / BackoffAndCancellation
(deftest every-backend-uses-the-same-retry-budget-and-backoff
  (doseq [backend [:postgres :sqlite :in-memory]]
    (let [attempts (atom 0) delays (atom [])]
      (with-redefs [retry/pause! #(swap! delays conj %)]
        (let [result (retry/transaction {} backend :append (constantly true)
                        #(do (swap! attempts inc) (throw (ex-info "contention" {}))))]
          (is (= ::anom/busy (::anom/category result)))
          (is (= 4 (:event-store/attempts result)))
          (is (= 4 @attempts))
          (is (every? true? (map (fn [delay base] (<= base delay (dec (* 2 base))))
                                 @delays [100 200 400])))))))
  (let [attempts (atom 0)]
    (retry/transaction {:write-max-retries 0} :in-memory :compact (constantly true)
                       #(do (swap! attempts inc) (throw (ex-info "contention" {}))))
    (is (= 1 @attempts))))

;; Allium: WriteContention.RetryScope
(deftest sql-contention-recognition-rejects-uncertain-outcomes
  (is (retry/sql-contention? :postgres (SQLException. "lock timeout" "55P03")))
  (is (retry/sql-contention? :sqlite (SQLException. "busy snapshot" "" 517)))
  (is (retry/sql-contention? :sqlite (SQLException. "locked shared cache" "" 262)))
  (doseq [backend [:postgres :sqlite]]
    (let [lock-error (if (= backend :postgres)
                       (SQLException. "lock timeout" "55P03")
                       (SQLException. "busy" "" 5))]
      (is (false? (retry/sql-contention?
                    backend (ex-info "rollback failed" {::retry/unsafe true} lock-error))))
      (is (false? (retry/sql-contention?
                    backend (doto (SQLException. "connection lost" "08006")
                              (.setNextException lock-error)))))))
  (is (false? (retry/sql-contention? :postgres (SQLException. "cancelled" "57014")))))

;; Allium: WriteContention, ConnectionFailureIsDiagnostic. Jolt's libpq driver
;; reports no SQLState; the store's connections put it in the error text, and
;; libpq's own connection failures map to the codes pgjdbc reports for them.
(deftest sql-state-is-read-from-libpq-text-when-the-driver-reports-none
  (is (= "55P03" (retry/sql-state (SQLException. "pg query failed: ERROR:  55P03: canceling statement due to lock timeout\nLOCATION:  ProcessInterrupts, postgres.c:3365\n"))))
  (is (= "57014" (retry/sql-state (SQLException. "pg query failed: ERROR:  57014: canceling statement due to statement timeout\n"))))
  (is (= "08001" (retry/sql-state (SQLException. "pg connect failed: connection to server at \"127.0.0.1\", port 5499 failed: Connection refused\n\tIs the server running on that host and accepting TCP/IP connections?\n"))))
  (is (nil? (retry/sql-state (SQLException. "pg connect failed: connection to server at \"127.0.0.1\", port 5432 failed: FATAL:  password authentication failed for user \"postgres\"\n")))
      "A server refusal during connect is not a connection-class failure")
  (is (= "08006" (retry/sql-state (SQLException. "pg query failed: server closed the connection unexpectedly\n\tThis probably means the server terminated abnormally\n"))))
  (is (= "08003" (retry/sql-state (SQLException. "pg query failed: "))))
  (is (= "08006" (retry/sql-state (SQLException. "ERROR:  55P03: lock timeout" "08006")))
      "A driver-reported SQLState wins")
  (is (nil? (retry/sql-state (SQLException. "database is locked"))))
  (is (retry/sql-contention? :postgres (SQLException. "pg query failed: ERROR:  55P03: canceling statement due to lock timeout\n")))
  (is (false? (retry/sql-contention?
                :postgres (ex-info "append" {} (SQLException. "pg query failed: server closed the connection unexpectedly\n"))))))

(deftest already-interrupted-writer-never-starts-an-attempt
  (let [attempts (atom 0)]
    (.interrupt (Thread/currentThread))
    (try
      (is (thrown? InterruptedException
                   (retry/transaction {} :in-memory :append (constantly true)
                                      #(swap! attempts inc))))
      (is (zero? @attempts))
      (finally (Thread/interrupted)))))
