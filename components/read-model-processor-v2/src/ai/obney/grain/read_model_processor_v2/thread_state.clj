(ns ai.obney.grain.read-model-processor-v2.thread-state
  "Scratch objects reused per thread. See thread_state.jolt for why Jolt differs.")

(defmacro scratch
  "The calling thread's instance from thread-local. create makes a fresh one
  where the runtime cannot reuse it safely; the JVM always can."
  [thread-local _create]
  `(.get ~(vary-meta thread-local assoc :tag 'ThreadLocal)))
