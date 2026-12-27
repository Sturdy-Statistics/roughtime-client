(ns roughtime-client.interop
  "Explicit public probes. Loading this namespace performs no requests."
  (:require [roughtime-client.request :as request]
            [roughtime-protocol.config :refer [ecosystem]]))

(defn- probe! [name]
  (let [{:keys [ok? results error]}
        (try
          (request/run-single-request (get ecosystem name))
          (catch Exception ex
            {:ok? false :error ex}))]
    (if ok?
      (println "PASS" name results)
      (println "FAIL" name (ex-message error)))
    ok?))

(defn -main [& _]
  ;; Try every preset even if an earlier server is unreachable.
  (let [outcomes (mapv probe! (sort (keys ecosystem)))
        passed (count (filter true? outcomes))]
    (println passed "of" (count outcomes) "public probes passed")
    (when (< passed (count outcomes))
      (System/exit 1))))
