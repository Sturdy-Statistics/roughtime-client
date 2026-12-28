(ns roughtime-client.request
  (:require
   [roughtime-protocol.client :refer [make-request process-time]])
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
  decoding, or the original transport, decoding or verification exception.
  An optional :max-elapsed-ns limits retries across the whole exchange."
  [server-map & {:keys [nonce max-elapsed-ns]}]
  (try
    (let [exchange (make-request server-map {:nonce nonce :max-elapsed-ns max-elapsed-ns})]
      {:ok? true
       :elapsed-ns (:elapsed-ns exchange)
       :exchange exchange
       :results (process-time exchange)})
    (catch ExceptionInfo ex {:ok? false :error ex})
    (catch IOException ex {:ok? false :error ex})))
