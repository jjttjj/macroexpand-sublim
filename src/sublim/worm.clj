(ns sublim.worm
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]))

(defn edn-str [x]
  (binding [*print-length* nil
            *print-level*  nil
            *print-meta*   true]
    (pr-str x)))

(defn read-edn [f]
  (edn/read-string (slurp f)))

(defmacro -worm [f encode decode body]
  `(let [f# (io/file ~f)]
     (if (.exists f#)
       (do
         (println "WARN:" (str f#) "already exists. Will not write/run body.")
         (try
           (~decode (slurp f#))
           (catch Throwable t#
             (println "WARN:" (str f#) "exists but could not decode:" (ex-message t#))
             (slurp f#))))
       (let [v# ~body
             s# (try
                  (~encode v#)
                  (catch Throwable t#
                    (println "WARN:" (str f#) "encode failed; not writing:" (ex-message t#))
                    (throw t#)))]
         (try
           (~decode s#)
           (catch Throwable t#
             (println "WARN:" (str f#) "encoded value is not round-trippable; writing as-is." "-" (ex-message t#))))
         (io/make-parents f#)
         (spit f# s#)
         (let [raw# (slurp f#)]
           (try
             (let [from-disk# (~decode raw#)]
               (when-not (= v# from-disk#)
                 (println "WARN:" (str f#) "data from disk does not match in-memory value"))
               from-disk#)
             (catch Throwable t2#
               (println "WARN:" (str f#) "wrote value but failed to decode on read-back:" (ex-message t2#))
               raw#)))))))

(defmacro defworm [dir sym body]
  `(def ~sym
     (let [f# (io/file ~dir (name (munge '~sym)))]
       (io/make-parents f#)
       (-worm f# ~edn-str ~edn/read-string ~body))))

(defn worm-get [dir sym]
  {:pre [(symbol? sym)]}
  (let [f (io/file dir (name (munge sym)))]
    (when (.exists f)
      (read-edn f))))


(comment

  (defworm "data/dev/worm" worm-example {:data "hello, world"})
  (defworm "data/dev/worm" worm-example2 (do (println "hello, worm")
                                             (+ 1 2 3)))

  (defworm "data/dev/worm" worm-example3 {:obj (Object.)})

  (mapv io/delete-file
    (.listFiles (io/file "data/dev/worm")))

  )
