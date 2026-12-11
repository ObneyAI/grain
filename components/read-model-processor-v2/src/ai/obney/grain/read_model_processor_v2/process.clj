(ns ai.obney.grain.read-model-processor-v2.process
  "Identity of operating-system processes for deferred-build ownership: a pid
  plus the process's start time, so a reused pid is never mistaken for the
  process that wrote a marker.")

(defn- handle-start-ms [^java.lang.ProcessHandle h]
  (some-> ^java.util.Optional (.startInstant (.info h))
          (.orElse nil)
          (#(.toEpochMilli ^java.time.Instant %))))

(defn start-ms
  "Process pid's start time in epoch milliseconds, or nil."
  [pid]
  (some-> ^java.util.Optional (java.lang.ProcessHandle/of (long pid))
          (.orElse nil)
          handle-start-ms))

(defn self
  "This process: {:pid :started}."
  []
  (let [h (java.lang.ProcessHandle/current)]
    {:pid (.pid h) :started (handle-start-ms h)}))

(defn running?
  "Whether process pid is alive and started at started."
  [pid started]
  (let [^java.util.Optional handle (java.lang.ProcessHandle/of (long pid))]
    (and (.isPresent handle)
         (let [^java.lang.ProcessHandle process (.get handle)]
           (and (.isAlive process) (= started (handle-start-ms process)))))))
