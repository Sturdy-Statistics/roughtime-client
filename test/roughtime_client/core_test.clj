(ns roughtime-client.core-test
  (:require [clojure.test :refer [deftest is testing]]
            [roughtime-client.core :as core]
            [roughtime-client.request :as request]
            [roughtime-protocol.client-udp :as udp]
            [roughtime-protocol.server :as server]
            [roughtime-protocol.sign :as sign]
            [roughtime-protocol.util :as u]))

(defn- local-server [key version]
  {:name "offline"
   :addresses [{:protocol "udp" :address "127.0.0.1:2002"}]
   :public-key (u/bytes->b64 (sign/public-key->raw-pub32 (.getPublic key)))
   :version-no version
   :msg-size 1024})

(defn- signed-transport [key]
  ;; Exercise the protocol's real packet construction, signing, decoding
  ;; and verification. Only the trip across the network is replaced.
  (let [cert (server/mint-new-certificate-map (.getPrivate key))]
    (fn [_ packet _]
      {:bytes (server/respond {:request-bytes packet :cert-map cert})})))

(deftest verified-response
  (let [key (sign/gen-ed25519-kp)]
    (with-redefs [udp/send-udp (signed-transport key)]
      (doseq [[version length] [[0 64] [0x8000000c 32]]]
        (testing (str "version " version)
          (let [server (local-server key version)
                nonce (byte-array (range length))
                {:keys [ok? results exchange]} (request/run-single-request server :nonce nonce)]
            (is (true? ok?))
            (is (= server (:server-map exchange)))
            (is (u/bytes= nonce (get-in exchange [:request "NONC"])))
            (is (integer? (:midp results)))
            (is (= (- (:local-time results) (:midp results)) (:skew results)))))))))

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
        attempts (atom 0)]
    ;; The transport returns nil on a receive timeout. Run the real retry
    ;; policy against a numeric loopback address without opening a socket.
    (with-redefs [udp/send-udp-once (fn [_ _ ^long _ms] (swap! attempts inc) nil)]
      (let [{:keys [ok? error results]} (request/run-single-request server)]
        (is (false? ok?))
        (is (nil? results))
        (is (= 3 @attempts))
        (is (= "No UDP response received" (ex-message error)))
        (is (= @attempts (:attempts (ex-data error))))))))

(deftest io-failure-preserves-the-cause
  (let [failure (java.net.UnknownHostException. "unresolvable")]
    (with-redefs [udp/send-udp (fn [& _] (throw failure))]
      (let [response (request/run-single-request (local-server (sign/gen-ed25519-kp) 0))]
        (is (false? (:ok? response)))
        (is (identical? failure (:error response)))))))

(deftest single-request-status
  (doseq [success? [true false]]
    (let [result (if success?
                   {:ok? true :results {:midp 123}}
                   {:ok? false :error (ex-info "No UDP response received" {:attempts 3})})
          out (java.io.StringWriter.)
          err (java.io.StringWriter.)]
      (with-redefs [request/run-single-request (constantly result)]
        (is (= success? (binding [*out* out *err* err] (core/process-request {} {}))))
        (is (= success? (boolean (re-find #":midp 123" (str out)))))
        (is (= (not success?) (boolean (re-find #"No UDP response" (str err)))))))))
