(ns roughtime-client.request
  (:require
   [roughtime-protocol.client :refer [make-request validate-response process-time]]
   [roughtime-protocol.time :as time])
  (:import
   (clojure.lang ExceptionInfo)
   (java.io IOException)))

(set! *warn-on-reflection* true)

;; Temporary compatibility with protocol 0.2.1. Remove these conversions
;; when the published process-time supplies precise times and the version.
(defn- mjd-micros [stamp]
  (let [day-unit (bit-shift-left 1 40)
        day (quot stamp day-unit)
        within-day (rem stamp day-unit)]
    (when (>= within-day 86400000000)
      (throw (ex-info "Unsupported MJD time of day" {:timestamp stamp})))
    (+ (* (- day 40587) 86400000000) within-day)))

(defn- legacy-time [parsed timing]
  (let [srep (get parsed "SREP")
        version (or (get srep "VER") (get parsed "VER") 0)
        result (assoc timing :response-version version)
        midpoint (get srep "MIDP")
        radius (get srep "RADI")]
    (when-not (integer? radius)
      (throw (ex-info "Missing or invalid RADI" {})))
    (cond
      (zero? version)
      (assoc result :midp-micros midpoint :radi-micros radius)

      (<= 0x80000000 version 0x80000007)
      (let [midp (mjd-micros midpoint)
            maxt (mjd-micros (get-in parsed ["CERT" "DELE" "MAXT"]))
            seconds (Math/floorDiv (long midp) 1000000)]
        (assoc result :midp-micros midp :radi-micros radius
               :midp seconds :maxt (Math/floorDiv (long maxt) 1000000)
               :skew (- (:local-time result) seconds)
               :online-key-expires-in (time/format-duration (quot (- maxt midp) 1000000))))

      :else
      (assoc result :midp-micros (*' midpoint 1000000) :radi-micros (*' radius 1000000)))))

(defn- precise-time [exchange]
  (let [result (process-time exchange)]
    (if (contains? result :midp-micros)
      result
      (legacy-time (:parsed exchange) result))))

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
       :results (precise-time exchange)})
    (catch ExceptionInfo ex {:ok? false :error ex})
    (catch IOException ex {:ok? false :error ex})))
