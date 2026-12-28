(ns roughtime-client.chain
  (:require
   [clojure.pprint            :as    p]
   [clojure.string            :as    str]
   [roughtime-protocol.util   :as    u]
   [roughtime-protocol.config :refer [ecosystem]]
   [roughtime-protocol.compat :refer [required-nonce-length]]
   [roughtime-client.request  :as    rq]
   [taoensso.truss            :refer [have]]))

;; The entire exchange, including backoff, shares one delay limit.
(def ^:private max-elapsed-ns 3000000000)

(defn- query [server previous initial-nonce]
  (let [fresh (when previous (u/gen-nonce {:len 32}))
        nonce (if previous
                (let [packet (have bytes? (get-in previous [:exchange :resp-bytes :bytes]))
                      length (required-nonce-length (:version-no server))]
                  (u/sha512-bytes length (u/concat-bytes [packet fresh])))
                initial-nonce)]
    (cond-> (rq/run-single-request server :nonce nonce :max-elapsed-ns max-elapsed-ns)
      fresh (assoc :rand fresh))))

(defn- get-intervals
  "Inclusive bounds in Unix microseconds for every verified result."
  [chain]
  (mapv (fn [{:keys [results]}]
          (let [midp (have integer? (:midp-micros results))
                radi (have integer? (:radi-micros results))]
            [(-' midp radi) (+' midp radi)]))
        chain))

;;; check timestamp consistency

(defn- validate-chain [chain]
  ;; RFC 10049 §8.2. Each later response may be arbitrarily far ahead.
  ;; Only an earlier lower bound above a later upper bound contradicts order.
  (let [bounds (get-intervals chain)
        n (count bounds)
        conflicts (vec (for [i (range n)
                             j (range (inc i) n)
                             :let [gap (-' (first (bounds i)) (second (bounds j)))]
                             :when (pos? gap)]
                         {:earlier-index i :later-index j :gap-micros gap}))]
    {:status (if (seq conflicts) :inconsistent :consistent)
     :conflicts conflicts}))

(defn- server-label [{:keys [name addresses]}]
  (if (str/blank? name)
    (:address (first (filter #(= "udp" (:protocol %)) addresses)))
    name))

(defn- print-conflicts [chain conflicts]
  (let [bounds (get-intervals chain)
        describe (fn [i]
                   (let [[lo hi] (bounds i)
                         server (get-in chain [i :exchange :server-map])]
                     (str "#" (inc i) " " (server-label server) " [" lo ", " hi "]")))]
    (println "Inconsistent signed timestamps (Unix microseconds).")
    (doseq [{:keys [earlier-index later-index gap-micros]} conflicts]
      (println (describe earlier-index) "followed by" (describe later-index)
               (str "(gap " gap-micros " µs)")))))

;;; print a table

(defn- print-chain [chain]
  (letfn [(row [{:keys [exchange results]} [lo hi]]
            ;; The protocol records the local clock in whole Unix seconds.
            ;; Subtract in microseconds before displaying decimal seconds.
            (let [local-us (*' (have integer? (:local-time results)) 1000000)
                  offset #(str (/ (bigdec (-' % local-us)) 1000000M))
                  server (:server-map exchange)]
              {:name (server-label server)
               :public-key (have string? (:public-key server))
               :response-version (u/long->hex (:response-version results))
               :lower-limit (offset lo)
               :upper-limit (offset hi)
               :expires-in (have string? (:online-key-expires-in results))}))]
    (p/print-table (map row chain (get-intervals chain)))))

;;; public API

(defn verified-replies
  "Return the vector indexed by :conflicts. A late reply can prove a
  contradiction even though it is excluded from the accepted :chain."
  [{:keys [chain delayed-entry]}]
  (cond-> chain delayed-entry (conj delayed-entry)))

(defn- failed-chain [chain server cause & [delayed-entry]]
  (let [result (cond-> {:status :failed :chain chain :failed-server server :error cause}
                 delayed-entry (assoc :delayed-entry delayed-entry))]
    (assoc result :conflicts (:conflicts (validate-chain (verified-replies result))))))

(defn run-chained-request
  "Query servers in the supplied order. A nil initial nonce selects a random
  one. Return :status, the accepted :chain and :conflicts with zero-based
  indexes into (verified-replies result). On failure, stop and retain the
  prefix, :failed-server, :error and any verified :delayed-entry."
  [servers initial-nonce]
  (if (empty? servers)
    (failed-chain [] nil (ex-info "No servers to query" {}))
    (loop [remaining (seq servers) chain []]
      (if remaining
        (let [server (first remaining)
              entry (try
                      (query server (peek chain) initial-nonce)
                      (catch Exception ex {:ok? false :error ex}))]
          (cond
            (not (:ok? entry)) (failed-chain chain server (:error entry))
            (> (:elapsed-ns entry) max-elapsed-ns)
            (let [cause (ex-info "Exchange exceeded the three-second limit"
                                 {:elapsed-ns (:elapsed-ns entry) :limit-ns max-elapsed-ns})]
              (failed-chain chain server cause entry))
            :else (recur (next remaining) (conj chain entry))))
        (assoc (validate-chain chain) :chain chain)))))

(defn print-result! [{:keys [status chain conflicts failed-server error] :as result}]
  (when (= :consistent status)
    (println "Signed timestamps are consistent with query order."))
  (let [verified (verified-replies result)]
    (binding [*out* *err*]
      (doseq [{:keys [exchange results]} verified
              :let [server (:server-map exchange)]]
        (when-let [notice (rq/version-fallback server results)]
          (println (server-label server) notice)))
      (when (seq conflicts)
        (print-conflicts verified conflicts))
      (when (= :failed status)
        (println "Chain failed at" (or (server-label failed-server) (str "request #" (inc (count chain))))
                 (str "(" (or (ex-message error) (type error)) ")")))))
  (when (seq chain)
    (print-chain chain)))

(defn run-chained-request-default
  "Visit the five default servers twice in one shuffled order, as one chain."
  []
  (let [names ["TimeNL" "Cloudflare-goog" "SturdyStatistics-v1" "roughtime.se" "TXRyan-v1"]
        order (shuffle (mapv ecosystem names))]
    (run-chained-request (into order order) nil)))
