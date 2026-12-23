(ns ai.obney.grain.schema-util.interface-test
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.schema-util.interface :as schema-util]
            [malli.core :as m]
            [malli.error :as me]))

(deftest validation-decides
  (schema-util/register! {::id :int ::thing [:map [:id ::id]]})
  (testing "validate and explain agree with malli for a name, a vector of names and an inline schema"
    (doseq [schema [::thing [:and :map ::thing] [:map [:id {:optional true} :int]]]
            value [{:id 1} {:id "1"} nil]]
      (is (= (m/validate schema value) (schema-util/validate schema value)))
      (is (= (me/humanize (m/explain schema value)) (me/humanize (schema-util/explain schema value))))
      (is (= (schema-util/validate schema value) (nil? (schema-util/explain schema value)))))))

(deftest last-writer-wins-for-the-next-validation
  (schema-util/register! {::part :int ::whole [:map [:part ::part]] ::other :keyword})
  (is (true? (schema-util/validate ::part 1)))
  (is (true? (schema-util/validate ::whole {:part 1})))
  (is (nil? (schema-util/explain ::whole {:part 1})))
  (schema-util/register! {::part :string})
  (is (false? (schema-util/validate ::part 1)))
  (is (true? (schema-util/validate ::part "1")))
  (testing "including through a schema that refers to the replaced one"
    (is (false? (schema-util/validate ::whole {:part 1})))
    (is (some? (schema-util/explain ::whole {:part 1})))
    (is (nil? (schema-util/explain ::whole {:part "1"}))))
  (testing "and names that were not replaced still resolve"
    (is (true? (schema-util/validate ::other :k)))))

(deftest an-unregistered-name-is-an-error-until-it-is-registered
  (dotimes [_ 2]
    (is (thrown? clojure.lang.ExceptionInfo (schema-util/validate ::late 1)))
    (is (thrown? clojure.lang.ExceptionInfo (schema-util/explain [:and :map ::late] 1))))
  (schema-util/register! {::late :int})
  (is (true? (schema-util/validate ::late 1))))

(deftest compiled-once-per-definition
  (schema-util/register! {::compiled [:map [:id :int]]})
  (let [prepared (atom 0)
        schema m/schema]
    (with-redefs [m/schema (fn [& args] (swap! prepared inc) (apply schema args))]
      (doseq [validate [#(schema-util/validate ::compiled {:id 1})
                        #(schema-util/explain ::compiled {:id 1})
                        #(schema-util/explain [:and :map ::compiled] {:id "x"})]]
        (validate)
        (let [after-first @prepared]
          (dotimes [_ 5] (validate))
          (is (= after-first @prepared))))
      (testing "and again after a registration"
        (let [before @prepared]
          (schema-util/register! {::compiled [:map [:id :string]]})
          (is (false? (schema-util/validate ::compiled {:id 1})))
          (is (< before @prepared)))))))

(deftest concurrent-registration-never-leaves-a-stale-answer
  (dotimes [round 200]
    (let [good (if (even? round) :int :string)
          readers (doall (repeatedly 4 #(future (dotimes [_ 20] (schema-util/validate ::raced 1)))))]
      (schema-util/register! {::raced good})
      (is (= (= good :int) (schema-util/validate ::raced 1)))
      (run! #(try (deref %) (catch Exception _ nil)) readers)
      (is (= (= good :int) (schema-util/validate ::raced 1))))))
