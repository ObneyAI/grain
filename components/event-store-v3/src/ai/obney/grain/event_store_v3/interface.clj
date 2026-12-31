(ns ai.obney.grain.event-store-v3.interface
  (:refer-clojure :exclude [read])
  (:require [ai.obney.grain.event-store-v3.interface.protocol :as p]
            [ai.obney.grain.event-store-v3.interface.schemas]
            [ai.obney.grain.event-store-v3.interface.event-definition :as definitions]
            [ai.obney.grain.event-store-v3.core :as core]
            [ai.obney.grain.event-store-v3.core.in-memory]))

(defn ->event
  [{:keys [_type _body _tags] :as args}]
  (core/->event args))

(defmacro defevent
  "Define a qualified event type with a description, required :schema and optional
   :history. The payload schema is registered under event-type. Use ->event to
   construct instances."
  [event-type description options]
  `(definitions/defevent ~event-type ~description ~options))

(defn event-definition [event-type]
  (definitions/event-definition event-type))

(defn event-definitions []
  (definitions/event-definitions))

(defn start
  [config]
  (core/start config))

(defn stop
  [event-store]
  (core/stop event-store))

(defn tenants
  [event-store]
  (core/tenants event-store))

(defn head
  "Return the tenant's latest committed event ID (including transaction markers),
   or nil for an empty tenant. Built-in stores read only durable metadata."
  [event-store tenant-id]
  (core/head event-store tenant-id))

(defn append
  [event-store args]
  (core/append event-store args))

(defn read
  [event-store args]
  (core/read event-store args))

(defn pressure-source
  "Return {:capacity n :sample f} or nil when unavailable. Calling f reports
   {:free n :waiting n} without borrowing a connection."
  [store]
  (when (satisfies? p/PressureSource store)
    (p/pressure-source store)))
