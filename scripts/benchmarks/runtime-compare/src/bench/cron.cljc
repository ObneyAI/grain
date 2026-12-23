(ns bench.cron
  "periodic-task's cron schedules: cron-utils on the JVM, cron.jolt on Jolt.
  Each call parses an expression and computes its next 100 fire times."
  (:require [ai.obney.grain.periodic-task.core :as core]
            [bench.util :as u]))

(def expressions
  {:every-5-minutes "*/5 * * * *"
   :weekday-mornings "0 9 * * 1-5"
   :first-monday-ish "30 2 1-7 * 1"})

(defn run [_]
  (let [cron-seq @#'core/cron-seq
        zone (java.time.ZoneId/of "America/New_York")]
    (doseq [[k expr] expressions]
      (u/micro! :periodic-task (keyword (str "next-100-" (name k)))
                #(dorun (take 100 (cron-seq expr zone)))))))
