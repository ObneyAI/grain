(ns ai.obney.grain.query-processor.interface.event-type-filters
  "Shared by defquery, the Datastar adapter and the exported clj-kondo hook."
  (:require [clojure.set :as set]))

(defn- expression? [x]
  (or (symbol? x) (seq? x)))

(defn- tag-map? [m form?]
  (and (map? m)
       (every? (fn [[k path]]
                 (and (or (keyword? k) (and form? (expression? k)))
                      (or (keyword? path) (and (vector? path) (seq path))
                          (and form? (expression? path)))))
               m)))

(defn valid-tags?
  ([tags] (valid-tags? tags false))
  ([tags form?]
   (or (nil? tags)
       (and form? (expression? tags))
       (tag-map? tags form?)
       (and (vector? tags)
            (every? #(or (and form? (expression? %))
                         (and (tag-map? % form?) (seq %))) tags)))))

(defn- predicate-value? [v]
  (and (ifn? v) (not (or (coll? v) (keyword? v) (symbol? v)))))

(defn- finding [code path message]
  {:code code :path (into [:datastar/event-type-filters] path) :message message})

(defn- conditional-branch? [branch]
  (or (contains? branch :when)
      (and (some? (:tags branch)) (not= {} (:tags branch)))))

(defn- shadowed-branch [filters types]
  (when (set? types)
    (let [known-types (set (filter keyword? types))]
      (first
       (keep-indexed (fn [i other]
                       (when (and (map? other) (set? (:types other)) (conditional-branch? other))
                         (let [shared (set/intersection known-types (:types other))]
                           (when (seq shared) [i shared]))))
                     filters)))))

(defn- branch-finding [filters i branch form?]
  (let [{:keys [types tags] pred :when} (when (map? branch) branch)
        unknown? #(and form? (expression? %))
        error (fn [code field message]
                (finding code (cond-> [i] field (conj field))
                         (str "Branch " (inc i) ": " message)))]
    (cond
      (unknown? branch) nil
      (not (map? branch))
      (error :datastar/invalid-event-type-filters nil "expected a map with :types and :tags or :when.")

      (some unknown? (keys branch)) nil
      (not-every? #{:types :tags :when} (keys branch))
      (error :datastar/invalid-event-type-filters nil "supported keys are :types, :tags and :when.")

      (not (or (unknown? types) (and (set? types) (seq types)
                                      (every? #(or (keyword? %) (unknown? %)) types))))
      (error :datastar/invalid-event-types :types "supply a nonempty set of event type keywords.")

      (not (valid-tags? tags form?))
      (error :datastar/invalid-filter-tags :tags "supply a tag map or a vector of nonempty tag maps.")

      (and (contains? branch :when) (not (or (unknown? pred) (predicate-value? pred))))
      (error :datastar/invalid-filter-predicate :when "supply a predicate taking [context event].")

      (not (conditional-branch? branch))
      (let [[j shared :as overlap] (shadowed-branch filters types)]
        (cond-> (error :datastar/unconditional-filter-branch nil
                       (str "remove this branch to inherit its types, or add :tags or :when."
                            (when overlap
                              (str " It bypasses branch " (inc j) " for " (pr-str shared) "."))))
          overlap (assoc :related-path [:datastar/event-type-filters j] :event-types shared))))))

(defn filter-finding
  "Return the first diagnostic. In form mode, defer expressions until route construction."
  [filters form?]
  (cond
    (and form? (expression? filters)) nil
    (not (vector? filters))
    (finding :datastar/invalid-event-type-filters [] "Supply a vector of refinements, or omit the option.")
    (empty? filters)
    (finding :datastar/empty-event-type-filters [] "Omit the empty filter vector to inherit subscribed event types.")
    :else (first (keep-indexed #(branch-finding filters %1 %2 form?) filters))))

(defn validate! [filters form? query-name location]
  (when-let [{:keys [message] :as diagnostic} (filter-finding filters form?)]
    (throw (ex-info (str query-name " :datastar/event-type-filters: " message)
                    (merge location diagnostic {:query/name query-name :severity :error})))))
