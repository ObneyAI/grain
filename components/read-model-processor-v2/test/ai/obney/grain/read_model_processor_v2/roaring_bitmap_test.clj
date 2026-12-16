(ns ai.obney.grain.read-model-processor-v2.roaring-bitmap-test
  "RoaringBitmap as the read-model processor uses it, against a sorted-set
  model and against serialized bytes recorded from org.roaringbitmap 1.x on
  the JVM. On the JVM this exercises Roaring itself; on Jolt, the stand-in in
  jolt_host.jolt, which must behave and serialize the same."
  (:require [clojure.test :refer [deftest is testing]])
  (:import [org.roaringbitmap RoaringBitmap]
           [java.nio ByteBuffer]))

(defn- bitmap [values]
  (let [b (RoaringBitmap.)] (doseq [v values] (.add b (int v))) b))

(defn- values [^RoaringBitmap b] (vec (.toArray b)))

(defn- model [values] (vec (sort (map #(bit-and (long %) 0xffffffff) (distinct values)))))

(defn- unsigned-sorted [^RoaringBitmap b]
  (mapv #(bit-and (long %) 0xffffffff) (values b)))

(defn- serialized ^bytes [^RoaringBitmap b]
  (let [out (ByteBuffer/allocate (.serializedSizeInBytes b))]
    (.serialize b out)
    (.array out)))

(defn- hex [^bytes bs]
  (apply str (map #(let [s (Integer/toHexString (bit-and 0xff %))] (if (= 1 (count s)) (str "0" s) s)) bs)))

(defn- checksum [^bytes bs]
  (reduce (fn [h b] (mod (+ (* 31 h) (bit-and 0xff b)) 4294967296)) 0 bs))

(defn- random-values [^java.util.Random rng n spread]
  (repeatedly n #(.nextInt rng (int spread))))

(deftest adds-and-removes-match-a-sorted-set
  (let [rng (java.util.Random. 42)]
    (doseq [[n spread] [[10 100] [3000 4000] [6000 7000] [5000 300000]]]
      (let [added (random-values rng n spread)
            removed (take (quot n 3) (shuffle added))
            b (bitmap added)]
        (is (= (model added) (unsigned-sorted b)) [n spread :add])
        (doseq [v removed] (.remove b (int v)))
        (let [expected (model (remove (set removed) added))]
          (is (= expected (unsigned-sorted b)) [n spread :remove])
          (is (= (count expected) (.getCardinality b)))
          (is (every? #(.contains b (int %)) (take 50 expected)))
          (is (not-any? #(.contains b (int %)) (take 50 removed))))))))

(deftest a-container-crosses-the-array-bitset-threshold-both-ways
  ;; 4096 values is the largest array container.
  (let [b (bitmap (range 4096))]
    (.add b (int 5000))
    (is (= 4097 (.getCardinality b)))
    (.remove b (int 5000))
    (.remove b (int 0))
    (is (= (vec (range 1 4096)) (values b)))
    (is (= 4095 (.getCardinality b)))))

(deftest or-and-and-not-match-set-algebra-without-touching-their-argument
  (let [rng (java.util.Random. 7)]
    (doseq [[na nb spread] [[3 3 10] [50 4000 9000] [4000 4000 5000] [5000 200 70000] [6000 6000 200000]]]
      (let [xs (random-values rng na spread) ys (random-values rng nb spread)
            a (bitmap xs) b (bitmap ys) b-before (values b)]
        (testing [na nb spread]
          (let [union (doto (bitmap xs) (.or b))]
            (is (= (model (concat xs ys)) (unsigned-sorted union)))
            (is (= b-before (values b)) "or leaves its argument alone")
            ;; The result must not share storage with the argument.
            (doseq [v (take 20 ys)] (.remove union (int v)))
            (is (= b-before (values b)) "changing the union leaves the argument alone"))
          (let [diff (doto (bitmap xs) (.andNot b))]
            (is (= (model (remove (set ys) xs)) (unsigned-sorted diff)))
            (is (= b-before (values b))))
          (is (= (count (filter (set (model ys)) (model xs)))
                 (RoaringBitmap/andCardinality a b))))))))

(deftest an-empty-bitmap-ored-with-another-is-an-independent-copy
  (let [source (bitmap [1 2 3 70000])
        copy (doto (RoaringBitmap.) (.or source))]
    (.add copy (int 4))
    (.remove copy (int 70000))
    (is (= [1 2 3 70000] (values source)))
    (is (= [1 2 3 4] (values copy)))))

(deftest serialization-matches-the-jvm-bytes
  (is (= "3a300000020000000000020001000100180000001e00000001000200030000007011"
         (hex (serialized (bitmap [3 1 2 70000 65536]))))
      "array containers")
  (is (= "3a300000040000000000010001000100ff7f0000ffff0000280000002c00000030000000320000000000ffff0000ffffffffffff"
         (hex (serialized (bitmap [0 65535 65536 131071 -1 2147483647]))))
      "container edges and unsigned order")
  (let [dense (serialized (bitmap (range 0 5000)))]
    (is (= [8208 2020958354] [(alength dense) (checksum dense)]) "a bitset container"))
  (let [mixed (serialized (bitmap (concat (range 0 9000 2) [70000 70001] (range 140000 141000 3))))]
    (is (= [8896 1197717472] [(alength mixed) (checksum mixed)]) "bitset and array containers")))

(deftest serialized-bitmaps-round-trip
  (let [rng (java.util.Random. 11)]
    (doseq [n [0 1 100 4096 4097 20000]]
      (let [b (bitmap (random-values rng n 200000))
            copy (doto (RoaringBitmap.) (.deserialize (ByteBuffer/wrap (serialized b))))]
        (is (= (values b) (values copy)) n)
        (is (= b copy) n)))))
