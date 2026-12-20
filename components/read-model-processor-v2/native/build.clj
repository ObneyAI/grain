;; Builds CRoaring into native/ with native/build.sh. Run from the component root
;; by `jolt roaring-native`, or by Jolt itself the first time the read-model
;; processor needs the library and no system libroaring is installed.
(require '[clojure.java.shell :refer [sh]])

(let [mac? (re-find #"^Mac" (System/getProperty "os.name"))
      target (str "native/" (if mac? "libroaring.dylib" "libroaring.so"))
      {:keys [exit out err]} (sh "sh" "native/build.sh" target)]
  (print out)
  (when-not (zero? exit)
    (throw (ex-info (str "failed to build CRoaring\n" err) {:exit exit}))))
