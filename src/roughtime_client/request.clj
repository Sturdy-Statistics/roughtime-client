(ns roughtime-client.request
  (:require
   [roughtime-protocol.client :refer [make-request validate-response process-time]])
  (:import
   (clojure.lang ExceptionInfo)
   (java.io IOException)))

(set! *warn-on-reflection* true)

(defn run-single-request
  "Return verified time and exchange data, or the original transport,
  decoding or verification exception in :error."
  [server-map & {:keys [nonce]}]
  (try
    (let [exchange (make-request server-map (cond-> {} nonce (assoc :nonce nonce)))]
      (when-not (validate-response exchange)
        (throw (ex-info "Response verification failed" {})))
      {:ok? true
       :exchange exchange
       :results (process-time exchange)})
    (catch ExceptionInfo ex {:ok? false :error ex})
    (catch IOException ex {:ok? false :error ex})))
