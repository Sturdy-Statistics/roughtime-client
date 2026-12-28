(ns roughtime-client.core-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [roughtime-client.chain :as chain]
            [roughtime-client.core :as core]
            [roughtime-client.interop :as interop]
            [roughtime-client.request :as request]
            [roughtime-protocol.client :as protocol]
            [roughtime-protocol.client-udp :as udp]
            [roughtime-protocol.config :as config]
            [roughtime-protocol.server :as server]
            [roughtime-protocol.sign :as sign]
            [roughtime-protocol.srep :as srep]
            [roughtime-protocol.util :as u]))

(defn- local-server [key version]
  {:name "offline"
   :addresses [{:protocol "udp" :address "127.0.0.1:2002"}]
   :public-key (u/bytes->b64 (sign/public-key->raw-pub32 (.getPublic key)))
   :version-no version
   :msg-size 1024})

(defn- signed-transport [key & [respond]]
  ;; Exercise the protocol's real packet construction, signing, decoding
  ;; and verification. Only the trip across the network is replaced.
  (let [cert (server/mint-new-certificate-map (.getPrivate key))
        respond (or respond server/respond)]
    (fn [_ packet {:keys [verify-response] :or {verify-response identity}}]
      (let [result (respond {:request-bytes packet :cert-map cert})]
        (verify-response {:bytes (first (:replies result))})))))

(deftest verified-response
  (let [key (sign/gen-ed25519-kp)]
    (with-redefs [udp/send-udp (signed-transport key)]
      (doseq [[version length] [[0 64] [0x80000008 32] [0x8000000c 32]]]
        (testing (str "version " version)
          (let [server (local-server key version)
                nonce (byte-array (range length))
                {:keys [ok? results exchange]} (request/run-single-request server :nonce nonce)]
            (is (true? ok?))
            (is (= server (:server-map exchange)))
            (is (= version (:response-version results)))
            (is (u/bytes= nonce (get-in exchange [:request "NONC"])))
            (is (integer? (:midp results)))
            (is (= (- (:local-time results) (:midp results)) (:skew results)))))))))

;; Offer RFC v1 to a peer that only speaks Google and the typed draft.
;; The pinned 0.3.0 client predates v1 and uses the original draft-05 fixture.
(def ^:private fallback-offer
  (if (contains? config/supported-versions-set 1) 1 0x80000005))

(def ^:private fallback-warning
  (format "Version fallback from 0x%08x to 0x8000000c" fallback-offer))

(defn- legacy-respond [request]
  (with-redefs [config/supported-versions [0 0x8000000c]
                config/supported-versions-set #{0 0x8000000c}]
    (server/respond request)))

(deftest signed-version-fallback
  (let [key (sign/gen-ed25519-kp)
        server (local-server key fallback-offer)
        out (java.io.StringWriter.)
        err (java.io.StringWriter.)]
    (with-redefs [udp/send-udp (signed-transport key legacy-respond)]
      (let [reply (request/run-single-request server)]
        (is (:ok? reply))
        (is (= fallback-offer (get-in reply [:exchange :server-map :version-no])))
        (is (= [fallback-offer] (get-in reply [:exchange :request "VER"])))
        (is (= 0x8000000c (get-in reply [:results :response-version])))
        (is (re-find #"0x8000000c" (with-out-str (#'chain/print-chain [reply]))))
        (let [warnings (java.io.StringWriter.)]
          (binding [*err* warnings]
            (with-out-str (chain/print-result! {:status :consistent :chain [reply]})))
          (is (= (str "offline " fallback-warning) (str/trim (str warnings))))))
      (is (true? (binding [*out* out *err* err] (core/process-request {} server))))
      (is (re-find #":response-version 2147483660" (str out)))
      (is (= fallback-warning (str/trim (str err)))))))

(deftest probes-require-the-requested-version
  (let [key (sign/gen-ed25519-kp)]
    (with-redefs [udp/send-udp (signed-transport key legacy-respond)
                  config/ecosystem {"match" (local-server key 0x8000000c)
                                    "fallback" (local-server key fallback-offer)
                                    "bad-key" (local-server (sign/gen-ed25519-kp) 0)}]
      (doseq [[name pass? diagnostic]
              [["match" true "PASS match"]
               ["fallback" false (str "FAIL fallback " fallback-warning)]
               ["bad-key" false "FAIL bad-key Invalid delegation signature"]]]
        (let [out (java.io.StringWriter.)]
          (is (= pass? (binding [*out* out] (#'interop/probe! name))))
          (is (str/includes? (str out) diagnostic)))))))

(deftest verification-failure
  ;; Google omits SRV, so the server answers and verification must reject
  ;; the unexpected signing identity.
  (let [server (local-server (sign/gen-ed25519-kp) 0)]
    (with-redefs [udp/send-udp (signed-transport (sign/gen-ed25519-kp))]
      (let [{:keys [ok? error results]} (request/run-single-request server)]
        (is (false? ok?))
        (is (= "Invalid delegation signature" (ex-message error)))
        (is (nil? results))))))

(deftest exhausted-retries
  (let [server (local-server (sign/gen-ed25519-kp) 0x8000000c)
        attempts (atom 0)
        now (atom 0)
        ;; 0.3.0 does not have a retry clock.
        clock (when-let [ctx (ns-resolve 'roughtime-protocol.client-udp '*retry-context*)]
                {ctx {:peers (atom {}) :now-ns #(deref now) :sleep-ns #(swap! now + %)}})]
    ;; The transport returns nil on a receive timeout. Run the real retry
    ;; policy against a numeric loopback address without opening a socket.
    (with-bindings (or clock {})
      (with-redefs [udp/send-udp-once (fn [_ _ ^long ms]
                                       (swap! attempts inc)
                                       (swap! now + (* ms 1000000))
                                       nil)]
        (let [{:keys [ok? error results]} (request/run-single-request server)]
          (is (false? ok?))
          (is (nil? results))
          (is (= 3 @attempts))
          (is (= "No UDP response received" (ex-message error)))
          (is (= @attempts (:attempts (ex-data error)))))))))

(deftest io-failure-preserves-the-cause
  (let [failure (java.net.UnknownHostException. "unresolvable")]
    (with-redefs [udp/send-udp (fn [& _] (throw failure))]
      (let [response (request/run-single-request (local-server (sign/gen-ed25519-kp) 0))]
        (is (false? (:ok? response)))
        (is (identical? failure (:error response)))))))

(deftest single-request-status
  (doseq [success? [true false]]
    (let [result (if success?
                   {:ok? true :results {:midp 123 :response-version 0}}
                   {:ok? false :error (ex-info "No UDP response received" {:attempts 3})})
          out (java.io.StringWriter.)
          err (java.io.StringWriter.)]
      (with-redefs [request/run-single-request (constantly result)]
        (is (= success? (binding [*out* out *err* err] (core/process-request {} {:version-no 0}))))
        (is (= success? (empty? (str err))))
        (is (= success? (boolean (re-find #":midp 123" (str out)))))
        (is (= (not success?) (boolean (re-find #"No UDP response" (str err)))))))))

(deftest signed-intervals-use-version-units
  (let [key (sign/gen-ed25519-kp)
        build srep/srep-bytes]
    (with-redefs [u/now-seconds (fn ^long [] 1700000000)
                  u/now-micros (fn ^long [] 1700000000250000)]
      (doseq [[version raw-radius midpoint radius]
              [[0          500000 1700000000250000 500000]
               [0x80000002     10 1700000000250000 10]
               [0x80000008 1000001 1700000000000000 1000001000000]
               [0x8000000c      10 1700000000000000 10000000]]]
        (testing (str "version " version)
          (with-redefs [udp/send-udp (signed-transport key)
                        srep/srep-bytes (fn [root opts] (build root (assoc opts :radi raw-radius)))]
            (let [reply (request/run-single-request (local-server key version))]
              (is (:ok? reply) (some-> reply :error ex-message))
              (is (= [midpoint radius] ((juxt :midp-micros :radi-micros) (:results reply))))
              (is (= [[(- midpoint radius) (+ midpoint radius)]]
                     (#'chain/get-intervals [reply]))))))))))

(deftest mjd-midnight
  ;; A decoded draft-02 reply one microsecond before UTC midnight on
  ;; 1970-01-01, received one second into the next day.
  (let [day (bit-shift-left 1 40)
        exchange {:now 86401
                  :parsed {"VER" 0x80000002
                           "SREP" {"MIDP" (+ (* 40587 day) 86399999999) "RADI" 10}
                           "CERT" {"DELE" {"MINT" (* 40587 day)
                                           "MAXT" (+ (* 40588 day) 1000000)}}}}]
    (with-redefs [protocol/make-request (constantly exchange)
                  protocol/validate-response (constantly :ok)]
      (let [reply (request/run-single-request {})
            result (:results reply)]
        (is (= [86399999999 10] ((juxt :midp-micros :radi-micros) result)))
        (is (= 0x80000002 (:response-version result)))
        (is (= [86399 86401 2 "1s"] ((juxt :midp :maxt :skew :online-key-expires-in) result)))
        (is (= [[86399999989 86400000009]] (#'chain/get-intervals [reply])))))))

(deftest chain-table-uses-precise-intervals-and-displays-seconds
  (let [entry {:exchange {:server-map {:name "offline" :public-key "test"}
                          :parsed {"SREP" {"RADI" 500000}}}
               :results {:midp 1 :local-time 1 :online-key-expires-in "1h" :response-version 0
                         :midp-micros 1250000 :radi-micros 500000}}
        output (with-out-str (#'chain/print-chain [entry]))]
    (is (= [[750000 1750000]] (#'chain/get-intervals [entry])))
    (is (re-find #":response-version" output))
    (is (re-find #"0x00000000" output))
    (is (re-find #"[|]\s+-0\.25\s+[|]\s+0\.75\s+[|]" output))))
