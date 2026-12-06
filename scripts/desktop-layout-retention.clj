;; Run with the sibling grain-example desktop-service source on the classpath.
;; See docs/desktop-layout-retention.md for the disposable store setup.
(ns desktop-layout-retention
  (:require [ai.obney.grain.event-retention.interface :as retention]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is run-tests testing]]
            [statekeeper.desktop-service.core.logic :as desktop]
            [statekeeper.desktop-service.core.read-models]
            [statekeeper.desktop-service.interface.schemas :as schema])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.time OffsetDateTime ZoneOffset]))

(es/defevent :desktop/layout-committed "The account's layout after one accepted interaction."
  {:schema [:map [:user-id :uuid] [:format :int] [:layout schema/layout]]
   :history {:retain-at-least "P1D" :keep-latest-per {:tags #{:user}}}})

(defn decode-layout [event]
  (if (= 1 (:format event))
    (:layout event)
    (throw (ex-info "Unsupported Desktop layout format"
                    {:format (:format event) :event/id (:event/id event)}))))

(rmp/defreadmodel :desktop committed-layouts
  {:version 1 :initial desktop/initial :key :user-id
   :events #{:desktop/layout-committed} :state-schema schema/layout}
  [_ event] (decode-layout event))

(defn account-query [user]
  {:tags #{[:user user]} :types #{:desktop/layout-committed} :reverse? true :limit 1})

(defn read-events [store query]
  (let [result (es/read store query)]
    (when (:cognitect.anomalies/category result)
      (throw (ex-info "Event read failed" result)))
    (into [] result)))

(defn prepare-change [store tenant user change]
  (let [query (account-query user)
        prior (first (read-events store (assoc query :tenant-id tenant)))
        layout (if prior (decode-layout prior) desktop/initial)
        prior-id (:event/id prior)
        next-layout (-> layout (desktop/apply-change change) (update :revision inc))]
    {:tenant-id tenant
     :cas (assoc query :predicate-fn
                 (fn [matches] (= prior-id (first (into [] (map :event/id) matches)))))
     :events [(es/->event {:type :desktop/layout-committed :tags #{[:user user]}
                           :body {:user-id user :format 1 :layout next-layout}})]}))

(defn append! [store request]
  (let [events (es/append store request)]
    (when-not (vector? events)
      (throw (ex-info "Append failed" events)))
    (first events)))

(defn apply-change! [store tenant user change]
  (append! store (prepare-change store tenant user change)))

(defn projected-layout [ctx user model]
  (let [account (rmp/scoped-context ctx {:tags #{[:user user]}})]
    (rmp/read-session account [model] #(rmp/value % model user desktop/initial))))

;; A compactor can replace the last row below a session's captured head before
;; its source scan starts. Discard that entire render if the tenant head moved.
(defn stable-session [store tenant render]
  (loop [attempt 1]
    (let [before (es/head store tenant)
          result (render)
          after (es/head store tenant)]
      (cond
        (some :cognitect.anomalies/category [before after])
        (throw (ex-info "Cannot verify tenant head" {:before before :after after}))
        (= before after) result
        (< attempt 3) (recur (inc attempt))
        :else (throw (ex-info "Retry Desktop read" {:cognitect.anomalies/category
                                                    :cognitect.anomalies/busy}))))))

(def changes
  [{:kind "open" :app "notes"}
   {:kind "drop" :app "notes" :point {:x 240 :y 290}}
   {:kind "open" :app "pomodoro"}
   {:kind "focus" :app "notes"}
   {:kind "move" :app "notes" :point {:x 89 :y 51}}
   {:kind "resize" :app "notes" :size {:w 300 :h 250}}])

(defn delta! [store tenant user change]
  (append! store {:tenant-id tenant
                  :events [(es/->event {:type :desktop/layout-changed :tags #{[:user user]}
                                        :body {:user-id user :change change}})]}))

(defn compact-batch! [admin tenant limit]
  (let [estimate (retention/estimate admin :desktop/layout-committed tenant limit)
        receipt (retention/compact! admin :desktop/layout-committed tenant limit)]
    (is (= (set (:eligible-event-ids estimate)) (set (:retention/deleted-event-ids receipt))))
    (is (= (set (:eligible-transaction-ids estimate)) (set (:retention/deleted-transaction-ids receipt))))
    (is (<= (:eligible-count estimate) limit))
    receipt))

(defn race-cold-read! [{:keys [event-store tenant-id] :as ctx} admin user]
  (let [change {:kind "close" :app "pomodoro"}
        _ (delta! event-store tenant-id user change)
        expected (projected-layout ctx user :desktop/layouts)
        source-read es/read
        pending? (atom true)
        attempts (atom [])
        result (with-redefs [es/read
                             (fn [store query]
                               (when (and (= #{:desktop/layout-committed} (:types query))
                                          (compare-and-set! pending? true false))
                                 (apply-change! store tenant-id user change)
                                 (is (= 1 (count (:retention/deleted-event-ids
                                                  (compact-batch! admin tenant-id 2))))))
                               (source-read store query))]
                 (stable-session event-store tenant-id
                   (fn []
                     (let [layout (projected-layout ctx user :desktop/committed-layouts)]
                       (swap! attempts conj layout)
                       layout))))]
    (is (= [desktop/initial expected] @attempts))
    (is (= expected result))))

(defn exercise! [store warm cold racing]
  (let [tenant (random-uuid) other (random-uuid) alice (random-uuid) bob (random-uuid)
        warm-ctx {:cache warm :event-store store :tenant-id tenant}
        cold-ctx (assoc warm-ctx :cache cold)
        race-ctx (assoc warm-ctx :cache racing)
        model :desktop/committed-layouts
        clock (atom (OffsetDateTime/now ZoneOffset/UTC))
        admin (retention/administration store {:clock #(deref clock)})
        blocked (retention/administration store
                  {:consumer-assessment (fn [_ _] [{:consumer :audit :requires :every-interaction}])})]
    ;; The original unbounded events and actual Desktop model are the oracle.
    (doseq [change changes] (delta! store tenant alice change))
    (doseq [change (take 4 changes)] (apply-change! store tenant alice change))
    (let [stale (prepare-change store tenant alice (first changes))
          bob-history (mapv #(delta! store tenant bob %) (take 2 changes))
          carol (random-uuid)
          carol-event (apply-change! store tenant carol (first changes))
          isolated (mapv #(apply-change! store other alice %) (take 2 changes))
          expected (projected-layout warm-ctx alice :desktop/layouts)]
      (is (= 4 (:revision (projected-layout warm-ctx alice model))))
      (doseq [change (drop 4 changes)] (apply-change! store tenant alice change))
      (is (= :cognitect.anomalies/conflict (:cognitect.anomalies/category (es/append store stale))))
      (let [head (es/head store tenant)
            invalid (assoc-in (prepare-change store tenant alice (first changes))
                              [:events 0 :layout :revision] "invalid")]
        (is (:cognitect.anomalies/category (es/append store invalid)))
        (is (= head (es/head store tenant))))
      (is (= expected (decode-layout (first (read-events store (assoc (account-query alice) :tenant-id tenant))))))
      (testing "consumer requiring individual operations vetoes activation"
        (is (false? (:safe? (retention/assess blocked :desktop/layout-committed))))
        (is (thrown? clojure.lang.ExceptionInfo (retention/activate! blocked :desktop/layout-committed)))
        (is (nil? (retention/active-activation store :desktop/layout-committed))))
      ;; Model a deployment with only current-state consumers from this point.
      (retention/activate! admin :desktop/layout-committed)
      (is (nil? (compact-batch! admin tenant 2)))
      (swap! clock #(.plusDays % 2))
      (doseq [size [2 2 1]]
        (is (= size (count (:retention/deleted-event-ids (compact-batch! admin tenant 2))))))
      (is (nil? (compact-batch! admin tenant 2)))
      (is (= [carol-event] (read-events store (assoc (account-query carol) :tenant-id tenant))))
      (is (= 1 (count (read-events store {:tenant-id tenant :types #{:desktop/layout-committed}
                                          :tags #{[:user alice]}}))))
      (is (= :cognitect.anomalies/conflict
             (:cognitect.anomalies/category (es/append store stale))))
      (is (= expected (projected-layout cold-ctx alice model) (projected-layout warm-ctx alice model)))
      (is (= bob-history (read-events store {:tenant-id tenant :types #{:desktop/layout-changed}
                                             :tags #{[:user bob]}})))
      (is (= isolated (read-events store {:tenant-id other :types #{:desktop/layout-committed}})))
      (testing "replace and compact after a cold session captures its source head"
        (race-cold-read! race-ctx admin alice))
      (testing "a stale reader rejects an incompatible surviving format"
        (let [request (prepare-change store tenant alice (first changes))]
          (append! store (assoc-in request [:events 0 :format] 2))
          (is (= 1 (count (:retention/deleted-event-ids (compact-batch! admin tenant 2)))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unsupported Desktop layout format"
                                (projected-layout warm-ctx alice model))))))))

(defn store-config [dir]
  (case (first *command-line-args*)
    "postgres" {:type :postgres :server-name "127.0.0.1" :port-number (second *command-line-args*)
                :database-name "desktop_retention_proof" :username "postgres" :password "proof"}
    "sqlite" {:type :sqlite :database-file (str (io/file dir "events.db"))}
    "memory" {:type :in-memory}))

(defn with-cache [dir name f]
  (let [cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir (str (io/file dir name)) :db-name "layouts"}))]
    (try (f cache) (finally (kv/stop cache)))))

(deftest desktop-recovery
  (let [dir (.toFile (Files/createTempDirectory "grain-desktop-retention-" (make-array FileAttribute 0)))]
    (try
      (let [store (es/start {:conn (store-config dir)})]
        (try
          (when (seq (es/tenants store))
            (throw (ex-info "Proof requires an empty disposable event store" {})))
          (with-cache dir "lagging"
            (fn [warm]
              (with-cache dir "cold"
                (fn [cold]
                  (with-cache dir "racing" #(exercise! store warm cold %))))))
          (finally (es/stop store))))
      (finally (run! io/delete-file (reverse (file-seq dir)))))))

(let [{:keys [fail error]} (run-tests 'desktop-layout-retention)]
  (shutdown-agents)
  (System/exit (if (zero? (+ fail error)) 0 1)))
