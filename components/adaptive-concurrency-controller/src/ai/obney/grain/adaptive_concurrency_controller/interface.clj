(ns ai.obney.grain.adaptive-concurrency-controller.interface
  (:require [ai.obney.grain.adaptive-concurrency-controller.core :as core]))

(defn initial-limit []
  (core/initial-limit))

(defn controller? [x]
  (core/controller? x))

(defn controller
  "observe must be non-blocking and return :busy, :hold or :spare."
  [capacity observe]
  (core/controller capacity observe))

(defn from-source [source]
  (core/from-source source))

(defn capacity [controller]
  (core/capacity controller))

(defn limit [controller]
  (core/limit controller))

(defn acquire!
  "Wait in arrival order. Returns false on cancellation. After a successful
   acquisition, call release! exactly once. running? must be non-blocking."
  [controller running?]
  (core/acquire! controller running?))

(defn release! [controller]
  (core/release! controller))

(defn pressure [free waiting]
  (core/pressure free waiting))
