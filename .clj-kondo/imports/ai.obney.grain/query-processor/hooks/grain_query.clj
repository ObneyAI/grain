(ns hooks.grain-query
  (:require [ai.obney.grain.query-processor.interface.event-type-filters :as filters]
            [clj-kondo.hooks-api :as api]))

(defn- check-event-type-filters! [{:keys [node]}]
  (let [[_ ns-node name-node opts] (:children node)]
    (when (and opts (api/map-node? opts))
      (doseq [[k value] (partition 2 (:children opts))
              :when (= :datastar/event-type-filters (api/sexpr k))]
        (when-let [{:keys [code path message]} (filters/filter-finding (api/sexpr value) true)]
          (let [branch (when-let [i (second path)] (nth (:children value) i))
                field (when-let [k (nth path 2 nil)]
                        (some (fn [[key val]] (when (= k (api/sexpr key)) val))
                              (partition 2 (:children branch))))
                query-name (keyword (name (api/sexpr ns-node)) (name (api/sexpr name-node)))]
            (api/reg-finding! (assoc (meta (or field branch value))
                                     :type code
                                     :message (str query-name " " path " " message)))))))))

(defn defquery [{:keys [node] :as ctx}]
  (let [[macro-node ns-node name-node & args] (:children node)]
    (when (and (api/keyword-node? ns-node) (api/token-node? name-node))
      (check-event-type-filters! ctx)
      (let [var-name (symbol (str (name (api/sexpr ns-node)) "-" (name (api/sexpr name-node))))
            opts (when (and (first args) (api/map-node? (first args))) (first args))
            declaration (if opts (rest args) args)
            defn-node (api/list-node (list* (with-meta (api/token-node 'defn) (meta macro-node))
                                            (with-meta (api/token-node var-name) (meta name-node))
                                            declaration))]
        {:node (if opts (api/list-node [(api/token-node 'do) opts defn-node]) defn-node)
         :defined-by 'ai.obney.grain.query-processor.interface/defquery}))))
