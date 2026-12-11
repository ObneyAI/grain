;; Extracts this platform's liblmdb from lmdbjava's native jar into native/.
;; Run from the component root by `jolt lmdb-native`, or by Jolt itself the
;; first time the store needs the library and no system liblmdb is installed.
(require '[clojure.java.io :as io]
         '[clojure.java.shell :refer [sh]])

(def version "0.9.33-5")

(let [mac? (re-find #"^Mac" (System/getProperty "os.name"))
      arch (case (System/getProperty "os.arch")
             ("aarch64" "arm64") "aarch64"
             ("amd64" "x86_64") "x86_64")
      entry (str "org/lmdbjava/native/" arch (if mac? "-macos-none.so" "-linux-gnu.so"))
      target (io/file "native" (if mac? "liblmdb.dylib" "liblmdb.so"))
      repo (or (System/getenv "GRENADINE_LOCAL_REPOSITORY")
               (str (System/getProperty "user.home") "/.m2/repository"))
      jar (io/file repo "org/lmdbjava/native" version (str "native-" version ".jar"))
      run! (fn [& args]
             (let [{:keys [exit err]} (apply sh args)]
               (when-not (zero? exit)
                 (throw (ex-info (str "failed: " (pr-str args) "\n" err) {:exit exit})))))]
  (when-not (.exists jar)
    (io/make-parents jar)
    (run! "curl" "-fsSL" "-o" (str jar)
          (str "https://repo1.maven.org/maven2/org/lmdbjava/native/" version
               "/native-" version ".jar")))
  (io/make-parents target)
  (run! "unzip" "-o" "-j" (str jar) entry "-d" "native")
  (.renameTo (io/file "native" (last (clojure.string/split entry #"/"))) target)
  (println "extracted" entry "->" (str target)))
