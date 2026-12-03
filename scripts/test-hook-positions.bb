#!/usr/bin/env bb
;; Run from the repository root with bb scripts/test-hook-positions.bb.
(require '[clojure.edn :as edn]
         '[clojure.java.shell :refer [sh]]
         '[clojure.string :as str]
         '[clojure.test :refer [deftest is run-tests testing]])

(defn export-dir [root package]
  (str root "/resources/clj-kondo.exports/ai.obney.grain/" package))

(defn analyse [config lines]
  (let [result (sh "clj-kondo" "--config-dir" config "--cache" "false" "--lint" "-"
                   "--config" "{:analysis {:locals true} :output {:format :edn}}"
                   :in (str/join "\n" lines))
        {:keys [analysis findings]} (edn/read-string (:out result))]
    (is (zero? (:exit result)) (pr-str findings))
    (is (empty? findings) (pr-str findings))
    analysis))

(defn check-range [source row token entry fields]
  (let [col (inc (str/index-of (nth source (dec row)) token))]
    (is (= [row col row (+ col (count token))] (mapv #(get entry %) fields)) token)))

(def name-range [:name-row :name-col :name-end-row :name-end-col])
(def token-range [:row :col :end-row :end-col])

(defn check-handler [config component macro-name]
  (let [ns-name (str "ai.obney.grain." component ".interface")
        source [(str "(ns fixture (:require [" ns-name " :as g]))")
                "(defn target [x] x)"
                (str "(g/" macro-name " :demo home")
                "  {} \"Home.\" [context]"
                "  (target context))"]
        analysis (analyse config source)
        definition (first (filter #(= 'demo-home (:name %)) (:var-definitions analysis)))
        call (first (filter #(= 'target (:name %)) (:var-usages analysis)))]
    (is (= (symbol ns-name macro-name) (:defined-by definition)))
    (check-range source 3 "home" definition name-range)
    (check-range source 5 "target" call name-range)))

(deftest exported-handler-hooks
  (doseq [[package suffix] [["grain-core" ""] ["grain-core-v2" "-v2"]]
          [component macro-name] [[(str "command-processor" suffix) "defcommand"]
                                  [(str "read-model-processor" suffix) "defreadmodel"]
                                  ["todo-processor-v2" "defprocessor"]
                                  ["periodic-task" "defperiodic"]]]
    (testing (str package "/" macro-name)
      (check-handler (export-dir (str "projects/" package) package) component macro-name)))
  (testing "shared query-processor export"
    (check-handler (export-dir "components/query-processor" "query-processor")
                   "query-processor" "defquery")))

(deftest exported-signal-bindings
  (let [source ["(ns fixture (:require [ai.obney.grain.datastar.ui :as ui]))"
                "(ui/with-signals [open? {:init false}"
                "                  count* {:init 0}]"
                "  [open? count*])"]
        analysis (analyse (export-dir "projects/grain-datastar" "grain-datastar") source)]
    (doseq [[sym row] [['open? 2] ['count* 3]]]
      (let [binding (first (filter #(= sym (:name %)) (:locals analysis)))
            usage (first (filter #(= sym (:name %)) (:local-usages analysis)))]
        (check-range source row (str sym) binding token-range)
        (check-range source 4 (str sym) usage token-range)
        (is (= (:id binding) (:id usage)))))))

(let [{:keys [fail error]} (run-tests 'user)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
