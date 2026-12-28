(ns roughtime-client.chain-test
  (:require [clojure.test :refer [deftest is testing]]
            [roughtime-client.chain :as chain]
            [roughtime-client.cli :as cli]
            [roughtime-client.core :as core]
            [roughtime-client.request :as request]
            [roughtime-protocol.client :as protocol]
            [roughtime-protocol.client-udp :as udp]
            [roughtime-protocol.config :as config]
            [roughtime-protocol.server :as server]
            [roughtime-protocol.sign :as sign]
            [roughtime-protocol.util :as u])
  (:import (java.security MessageDigest)))

(defn- check-order [& times]
  (let [entries (mapv (fn [[midpoint radius]]
                        {:results {:midp-micros midpoint :radi-micros radius}})
                      times)]
    (#'chain/validate-chain entries)))

(deftest elapsed-time-is-allowed
  (testing "The last two intervals overlap, but the first was much earlier"
    (is (= {:status :consistent :conflicts []}
           (check-order [10 1] [100 2] [101 2]))))
  (testing "A midpoint can go backward when the intervals touch"
    (is (= :consistent (:status (check-order [103 1] [101 1]))))))

(deftest contradictions-identify-pairs
  (testing "The middle interval overlaps both ends and hides a 1 µs reversal"
    (is (= {:status :inconsistent
            :conflicts [{:earlier-index 0 :later-index 2 :gap-micros 1}]}
           (check-order [105 2] [103 10] [100 2]))))
  (testing "Two conflicting measurements cannot identify an individual culprit"
    (is (= {:status :inconsistent
            :conflicts [{:earlier-index 0 :later-index 1 :gap-micros 5}]}
           (check-order [111 1] [104 1]))))
  (testing "Report every conflicting pair in query order"
    (is (= [{:earlier-index 0 :later-index 1 :gap-micros 8}
            {:earlier-index 0 :later-index 2 :gap-micros 18}
            {:earlier-index 1 :later-index 2 :gap-micros 8}]
           (:conflicts (check-order [30 1] [20 1] [10 1]))))))

(defn- link-nonce [entries i length fresh]
  (let [packet (get-in entries [(dec i) :exchange :resp-bytes :bytes])
        md (MessageDigest/getInstance "SHA-512")]
    (.update md ^bytes packet)
    (take length (.digest md ^bytes fresh))))

(defn- signed-reply [cert packet {:keys [verify-response] :or {verify-response identity}}]
  (verify-response {:bytes (first (:replies (server/respond {:request-bytes packet :cert-map cert})))}))

(deftest reconstruct-signed-links
  (let [key (sign/gen-ed25519-kp)
        cert (server/mint-new-certificate-map (.getPrivate key))
        pub (u/bytes->b64 (sign/public-key->raw-pub32 (.getPublic key)))
        servers (mapv #(hash-map :name "offline" :public-key pub :version-no % :msg-size 1024)
                      [0x8000000c 0 0x80000008])
        initial (byte-array (range 32))
        draws (atom 0)]
    (with-redefs [shuffle (fn [_] (throw (AssertionError. "Explicit sequence was shuffled")))
                  udp/send-udp (fn [_ packet opts] (signed-reply cert packet opts))
                  u/gen-nonce (fn [& {:keys [len] :or {len 32}}]
                                (byte-array len (byte (swap! draws inc))))]
      (let [entries (:chain (chain/run-chained-request servers initial))]
        (is (= 3 (count entries)))
        (is (every? #(nat-int? (:elapsed-ns %)) entries))
        (is (= 2 @draws))
        (is (nil? (:rand (first entries))))
        (is (u/bytes= initial (get-in entries [0 :exchange :request "NONC"])))
        ;; Recompute from the complete signed packet, including any header.
        ;; The next server determines the nonce length.
        (doseq [[i length] [[1 64] [2 32]]]
          (let [expected-rand (byte-array 32 (byte i))]
            (is (= (vec expected-rand) (vec (:rand (entries i)))))
            (is (= (link-nonce entries i length expected-rand)
                   (seq (get-in entries [i :exchange :request "NONC"]))))))))))

(deftest print-signed-chain-with-manual-servers
  (let [key (sign/gen-ed25519-kp)
        cert (server/mint-new-certificate-map (.getPrivate key))
        pub (u/bytes->b64 (sign/public-key->raw-pub32 (.getPublic key)))
        servers (mapv #(:server (cli/parse ["--address" % "--public-key" pub
                                            "--version-no" "0x8000000c"]))
                      ["127.0.0.1:2002" "127.0.0.1:2003"])]
    (with-redefs [udp/send-udp (fn [_ packet opts] (signed-reply cert packet opts))]
      (let [result (chain/run-chained-request servers nil)]
        (is (= :consistent (:status result)))
        (is (= servers (mapv #(get-in % [:exchange :server-map]) (:chain result))))
        (let [table (with-out-str (chain/print-result! result))]
          (is (re-find #"127\.0\.0\.1:2002" table))
          (is (re-find #"127\.0\.0\.1:2003" table)))))))

(def endpoints
  (mapv #(hash-map :name % :version-no 0x8000000c :public-key "offline")
        ["A" "B" "C"]))

(defn- reply [server midpoint]
  {:ok? true
   :elapsed-ns 0
   :exchange {:server-map server :resp-bytes {:bytes (byte-array [1 2 3])}}
   :results {:midp-micros midpoint :radi-micros 1 :response-version (:version-no server)
             :local-time 0 :online-key-expires-in "1h"}})

(deftest unnamed-server-diagnostics
  (let [server {:addresses [{:protocol "tcp" :address "other:1234"}
                            {:protocol "udp" :address "local:2002"}]
                :public-key "offline" :version-no 0x8000000b}
        late {:addresses [{:protocol "udp" :address "late:5319"}]
              :public-key "offline" :version-no 1}
        first-reply (assoc-in (reply server 20) [:results :response-version] 0x8000000c)
        delayed (assoc-in (reply late 10) [:results :response-version] 0x8000000c)
        result {:status :failed :chain [first-reply (reply (first endpoints) 15)]
                :delayed-entry delayed
                :conflicts [{:earlier-index 0 :later-index 1 :gap-micros 3}
                            {:earlier-index 0 :later-index 2 :gap-micros 8}]
                :failed-server late :error (ex-info "Exchange exceeded the three-second limit" {})}
        err (java.io.StringWriter.)]
    (binding [*err* err] (with-out-str (chain/print-result! result)))
    (is (re-find #"local:2002 Version fallback" (str err)))
    (is (re-find #"late:5319 Version fallback" (str err)))
    (is (re-find #"#1 local:2002 .*#2 A " (str err)))
    (is (re-find #"#1 local:2002 .*#3 late:5319 " (str err)))
    (is (re-find #"Chain failed at late:5319 .*three-second limit" (str err)))))

(deftest returns-outcomes-without-printing
  (doseq [[times status conflicts]
          [[[10 20 30] :consistent []]
           [[20 10 30] :inconsistent [{:earlier-index 0 :later-index 1 :gap-micros 8}]]]]
    (let [output (java.io.StringWriter.)
          replies (zipmap endpoints times)
          result (with-redefs [request/run-single-request
                               (fn [server & _] (reply server (replies server)))]
                   (binding [*out* output *err* output]
                     (chain/run-chained-request endpoints nil)))]
      (is (= "" (str output)))
      (is (= status (:status result)))
      (is (= conflicts (:conflicts result)))
      (is (= times (mapv #(get-in % [:results :midp-micros]) (:chain result)))))))

(deftest stop-at-first-failure
  (let [[a b] endpoints
        first-reply (reply a 10)]
    (doseq [cause [(java.net.SocketTimeoutException. "timeout")
                   (ex-info "invalid signature" {})]]
      (let [calls (atom [])
            result (with-redefs [request/run-single-request
                                 (fn [server & _]
                                   (swap! calls conj server)
                                   (if (= a server) first-reply {:ok? false :error cause}))]
                     (chain/run-chained-request endpoints nil))]
        (is (= [a b] @calls))
        (is (= :failed (:status result)))
        (is (= [first-reply] (:chain result)))
        (is (= [first-reply] (chain/verified-replies result)))
        (is (= b (:failed-server result)))
        (is (identical? cause (:error result)))))))

(deftest stop-on-excessive-delay
  (let [[a b] endpoints
        calls (atom [])
        result (with-redefs [request/run-single-request
                             (fn [server & _]
                               (swap! calls conj server)
                               (assoc (reply server 10) :elapsed-ns
                                      (if (= a server) 3000000000 3000000001)))]
                 (chain/run-chained-request endpoints nil))]
    (is (= [a b] @calls))
    (is (= :failed (:status result)))
    (is (empty? (:conflicts result)))
    (is (= [3000000000] (mapv :elapsed-ns (:chain result))))
    (is (= b (:failed-server result)))
    (is (= 3000000001 (get-in result [:delayed-entry :elapsed-ns])))
    (is (= 3000000001 (:elapsed-ns (ex-data (:error result)))))))

(deftest delayed-signed-reply-contradicts-a-nonadjacent-reply
  ;; With a ten-second radius, B overlaps both A and C. Only A and C conflict.
  (let [key (sign/gen-ed25519-kp)
        pub (u/bytes->b64 (sign/public-key->raw-pub32 (.getPublic key)))
        version (if (contains? config/supported-versions-set 1) 1 0x8000000c)
        servers (mapv #(hash-map :name % :public-key pub :version-no version)
                      ["Alpha" "Bravo" "Charlie" "Delta"])
        calls (atom [])
        now (atom 1700000000)
        make-request protocol/make-request]
    (with-redefs [u/now-seconds (fn ^long [] @now)
                  u/now-micros (fn ^long [] (* 1000000 @now))]
      (let [cert (server/mint-new-certificate-map (.getPrivate key))
            send (fn [{:keys [name]} packet opts]
                   (swap! calls conj name)
                   (reset! now (+ 1700000000 ({"Alpha" 30 "Bravo" 15 "Charlie" 0} name)))
                   (signed-reply cert packet opts))
            result (with-redefs [udp/send-udp send
                                 protocol/make-request
                                 (fn [server opts]
                                   (assoc (make-request server opts) :elapsed-ns
                                          (if (= "Charlie" (:name server)) 3000000001 1)))]
                     (chain/run-chained-request servers nil))
            out (java.io.StringWriter.)
            err (java.io.StringWriter.)]
        (is (= ["Alpha" "Bravo" "Charlie"] @calls))
        (is (= :failed (:status result)))
        (is (= (take 2 servers) (map #(get-in % [:exchange :server-map]) (:chain result))))
        (is (= (servers 2) (:failed-server result)
               (get-in result [:delayed-entry :exchange :server-map])))
        (is (= (conj (:chain result) (:delayed-entry result)) (chain/verified-replies result)))
        (is (= [{:earlier-index 0 :later-index 2 :gap-micros 10000000}] (:conflicts result)))
        (with-redefs [chain/run-chained-request-default (constantly result)]
          (is (= 1 (binding [*out* out *err* err] (core/process-chain)))))
        (is (re-find #"#1 Alpha .*#3 Charlie .*gap 10000000 µs" (str err)))
        (is (re-find #"Chain failed at Charlie .*three-second limit" (str err)))
        (is (re-find #"Bravo" (str out)))
        (is (not (re-find #"Charlie" (str out))))))))

(deftest delayed-reply-retains-prefix-conflicts
  (let [result (with-redefs [request/run-single-request
                             (fn [server & _]
                               (case (:name server)
                                 "A" (reply server 20)
                                 "B" (reply server 10)
                                 "C" (assoc (reply server 8) :elapsed-ns 3000000001)))]
                 (chain/run-chained-request endpoints nil))]
    (is (= [{:earlier-index 0 :later-index 1 :gap-micros 8}
            {:earlier-index 0 :later-index 2 :gap-micros 10}]
           (:conflicts result))
        "Keep the earlier contradiction and allow B and C to touch")))

(deftest chain-retry-budget
  (let [[a b] endpoints
        calls (atom [])
        verified (atom [])]
    (with-redefs [protocol/make-request
                  (fn [server opts]
                    (swap! calls conj [server (:max-elapsed-ns opts)])
                    {:server-map server
                     :resp-bytes {:bytes (byte-array 32)}
                     :elapsed-ns (if (= server a) 3000000000 3000000001)})
                  protocol/validate-response
                  (fn [exchange] (swap! verified conj (:server-map exchange)) :ok)
                  protocol/process-time (constantly {:midp-micros 10 :radi-micros 1})]
      (is (:ok? (request/run-single-request a)))
      (let [result (chain/run-chained-request endpoints nil)]
        (is (= [[a nil] [a 3000000000] [b 3000000000]] @calls))
        (is (= [a a b] @verified) "Timing information never replaces verification")
        (is (= :failed (:status result)))
        (is (= [3000000000] (mapv :elapsed-ns (:chain result))))
        (is (= 3000000001 (get-in result [:delayed-entry :elapsed-ns])))))))

(deftest interrupted-chain-retains-earlier-conflicts
  (let [cause (IllegalArgumentException. "invalid packet")
        result (with-redefs [request/run-single-request
                             (fn [server & _]
                               (case (:name server)
                                 "A" (reply server 20)
                                 "B" (reply server 10)
                                 "C" (throw cause)))]
                 (chain/run-chained-request endpoints nil))]
    (is (= :failed (:status result)))
    (is (identical? cause (:error result)))
    (is (= [{:earlier-index 0 :later-index 1 :gap-micros 8}] (:conflicts result)))))

(deftest chain-cli-status
  (let [[a b] endpoints]
    (doseq [[code result diagnostic]
            [[0 {:status :consistent :chain [(reply a 10) (reply b 20)]} #"^$"]
             [1 {:status :failed :chain [(reply a 10)]
                 :failed-server b :error (ex-info "timeout" {})} #"B.*timeout"]
             [2 {:status :inconsistent :chain [(reply a 20) (reply b 10)]
                 :conflicts [{:earlier-index 0 :later-index 1 :gap-micros 8}]}
              #"#1 A .*#2 B .*gap 8 µs"]]]
      (let [out (java.io.StringWriter.)
            err (java.io.StringWriter.)]
        (with-redefs [chain/run-chained-request-default (constantly result)]
          (is (= code (binding [*out* out *err* err] (core/process-chain))))
          (is (re-find diagnostic (str err)))
          (is (re-find #":lower-limit" (str out)))
          (is (= (zero? code) (boolean (re-find #"consistent with query order" (str out))))))))))

(deftest empty-chain-cannot-report-success
  (is (= :failed (:status (chain/run-chained-request [] nil)))))

(deftest default-chain-repeats-one-shuffle
  (let [key (sign/gen-ed25519-kp)
        pub (u/bytes->b64 (sign/public-key->raw-pub32 (.getPublic key)))
        names ["int08h" "Cloudflare" "SturdyStatistics" "roughtime.se" "TXRyan"]
        servers (zipmap names (map #(hash-map :name % :public-key pub
                                               :version-no 0x8000000c :msg-size 1024) names))
        shuffles (atom 0)
        calls (atom [])
        ;; Both passes are internally consistent. Only replies 5 and 6 conflict.
        offsets [10 20 30 40 100 50 110 120 130 140]
        now (atom 1700000000)]
    (with-redefs [config/ecosystem servers
                  shuffle (fn [xs] (swap! shuffles inc) (vec (reverse xs)))
                  u/now-seconds (fn ^long [] @now)
                  u/now-micros (fn ^long [] (* 1000000 @now))]
      (let [cert (server/mint-new-certificate-map (.getPrivate key))
            send (fn [server packet opts]
                   (reset! now (+ 1700000000 (offsets (count @calls))))
                   (swap! calls conj (:name server))
                   (signed-reply cert packet opts))
            {:keys [chain status conflicts]} (with-redefs [udp/send-udp send]
                                               (chain/run-chained-request-default))]
        (is (= 1 @shuffles))
        (is (= (concat (reverse names) (reverse names)) @calls))
        (is (= 10 (count chain)))
        (is (= :inconsistent status))
        (is (= [[4 5]] (mapv (juxt :earlier-index :later-index) conflicts)))
        (when (= 10 (count chain))
          (is (= 32 (count (get-in chain [0 :exchange :request "NONC"]))))
          (let [fresh (:rand (chain 5))]
            (is (= 32 (count fresh)))
            (is (= (link-nonce chain 5 32 fresh)
                   (seq (get-in chain [5 :exchange :request "NONC"]))))))))))
