(ns ai.obney.grain.schema-util.interface
  (:require [malli.core :as m]
            [malli.registry :as mr]
            [malli.experimental.time :as mt]
            #?@(:clj [[clojure.core.async.impl.protocols :refer [Channel]]])))

(def registry* (atom (merge (mt/schemas) (m/default-schemas))))

(defn register!
  [schema-map]
  (swap! registry* merge schema-map))

#?(:clj (defmacro defschemas
          [symbol schema-map]
          `(do
             (#'register! ~schema-map)
             (def ~symbol ~schema-map))))

(def ^:private default-registry (mr/mutable-registry registry*))

(mr/set-default-registry! default-registry)

;;
;; Validation
;;

(def ^:private compiled
  "Validators and explainers by schema, for the :registry value they were
  compiled against. Any registration replaces that value, which discards them:
  a compiled schema holds the definitions of every schema it refers to."
  (atom {}))

(defn- named?
  "Whether schema is a name, or a vector of names such as [:and ::a ::b]. Only
  these are kept: an inline schema may be built afresh on every call."
  [schema]
  (or (keyword? schema)
      (and (vector? schema) (every? keyword? schema))))

(defn- compile-once [kind compile schema]
  (if-not (and (named? schema)
               ;; Someone may have installed another default registry, whose
               ;; changes are not visible here.
               (identical? default-registry @@#'mr/registry*))
    (compile schema)
    (let [registry @registry*
          {current :registry :as cache} @compiled]
      (or (when (identical? registry current)
            (get-in cache [kind schema]))
          (let [f (compile schema)]
            (swap! compiled
                   (fn [cache]
                     (assoc-in (if (identical? registry (:registry cache)) cache {:registry registry})
                               [kind schema] f)))
            f)))))

(defn validate
  "Whether value conforms to schema, as malli.core/validate. The validator of a
  registered name is compiled once and reused until the registry changes, where
  malli.core/validate compiles it on every call."
  [schema value]
  ((compile-once :validator m/validator schema) value))

(defn explain
  "Why value does not conform to schema, or nil when it does, as
  malli.core/explain. Compiled once, like validate."
  [schema value]
  ((compile-once :explainer m/explainer schema) value))

;;
;; Default Schemas
;;

#?(:clj (defschemas schemas
          {::channel [:fn #(satisfies? Channel %)]})
   :cljs (register! {}))


