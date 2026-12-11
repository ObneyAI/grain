(ns ai.obney.grain.read-model-processor-v2.strings
  "String access the ordered key codec and text search share across runtimes.

  The key codec is defined over UTF-16 code units and text search over code
  points. On the JVM a String is UTF-16, so these macros expand to the plain
  String and StringBuilder calls. Jolt (strings.jolt) indexes strings by code
  point, so there the same names expand to explicit UTF-16 and code point
  conversions, and both runtimes produce the same bytes and terms.")

(defmacro with-utf16-units
  "Bind units to s viewed as UTF-16 code units, for utf16-count and utf16-at."
  [[units s] & body]
  `(let [~(vary-meta units assoc :tag 'String) ~s] ~@body))

(defmacro utf16-count
  "The number of UTF-16 code units in units."
  [units]
  `(.length ~(vary-meta units assoc :tag 'String)))

(defmacro utf16-at
  "The UTF-16 code unit at index i of units, as an int."
  [units i]
  `(int (.charAt ~(vary-meta units assoc :tag 'String) ~i)))

(defmacro utf16-builder
  "A builder that assembles a string from UTF-16 code units."
  []
  `(StringBuilder.))

(defmacro append-utf16!
  "Append one UTF-16 code unit to a utf16-builder."
  [builder unit]
  `(.append ~(vary-meta builder assoc :tag 'StringBuilder) (char ~unit)))

(defmacro utf16-builder-string
  "The string a utf16-builder holds."
  [builder]
  `(.toString ~(vary-meta builder assoc :tag 'StringBuilder)))

(defmacro code-points-string
  "The string of count code points of points (an int array) from offset."
  [points offset count]
  `(String. ~(vary-meta points assoc :tag 'ints) (int ~offset) (int ~count)))
