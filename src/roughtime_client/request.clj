(ns roughtime-client.request
  (:require
   [roughtime-protocol.client :refer [make-request validate-response process-time]])
  (:import
   (clojure.lang ExceptionInfo)
   (java.io IOException)))

(set! *warn-on-reflection* true)

(defn version-fallback
  "Describe a verified reply that used a different version, or return nil."
  [server results]
  (let [requested (:version-no server)
        actual (:response-version results)]
    (when (not= requested actual)
      (format "Version fallback from 0x%08x to 0x%08x" requested actual))))

(defn run-single-request
  "Return verified time, exchange data and elapsed nanoseconds through
  decoding, or the original transport, decoding or verification exception."
  [server-map & {:keys [nonce]}]
  (try
    (let [start (System/nanoTime)
          exchange (make-request server-map (cond-> {} nonce (assoc :nonce nonce)))
          elapsed (unchecked-subtract (System/nanoTime) start)]
      (when-not (validate-response exchange)
        (throw (ex-info "Response verification failed" {})))
      {:ok? true
       :elapsed-ns elapsed
       :exchange exchange
       :results (process-time exchange)})
    (catch ExceptionInfo ex {:ok? false :error ex})
    (catch IOException ex {:ok? false :error ex})))
