(ns roughtime-client.interop
  "Explicit public probes. Loading this namespace performs no requests."
  (:require [roughtime-client.request :as request]
            [roughtime-protocol.config :refer [ecosystem]]))

(defn- probe! [name]
  (let [server (get ecosystem name)
        {:keys [ok? results error]}
        (try
          (request/run-single-request server)
          (catch Exception ex
            {:ok? false :error ex}))
        fallback (when ok? (request/version-fallback server results))]
    (cond
      (not ok?) (do (println "FAIL" name (ex-message error)) false)
      fallback  (do (println "FAIL" name fallback) false)
      :else     (do (println "PASS" name results) true))))

(defn -main [& _]
  ;; Try every preset even if an earlier server is unreachable.
  (let [outcomes (mapv probe! (sort (keys ecosystem)))
        passed (count (filter true? outcomes))]
    (println passed "of" (count outcomes) "public probes passed")
    (when (< passed (count outcomes))
      (System/exit 1))))
