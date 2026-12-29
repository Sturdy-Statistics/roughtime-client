(ns roughtime-client.cli-exchange-test
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [roughtime-client.core :as core]
            [roughtime-client.interop :as interop]
            [roughtime-protocol.client-udp :as udp]
            [roughtime-protocol.config :as config]
            [roughtime-protocol.request :as request]
            [roughtime-protocol.server :as server]
            [roughtime-protocol.sig :as sig]
            [roughtime-protocol.sign :as sign]))

(def ^:private draft 0x8000000c)
(def ^:private wire-text {1 "1" draft "0x8000000c" 0x80000384 "0x80000384"})

;; Roughenough aa28f53a, crates/roughenough-integration/src/main.rs.
;; The zero seed is public test material. Use this pin only on loopback.
(def p384-test-key "A4EECj5MR6catlE1LdOSMpbZ6P4P8E5VEiiLZxOfny5GvXbaVnguGRUGrGczlEsmaQAAAA==")

(defn- invoke [address public-key offered]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        status (binding [*out* out *err* err]
                 (core/run-cli ["--address" address "--public-key" public-key
                                "--version-no" (wire-text offered)
                                "--print-request" "--print-response"]))]
    {:status status :out (str out) :err (str/trim (str err))}))

(defn check-exchange
  "Exercise the CLI entry point and check the three printed EDN maps.
  Shared with the opt-in UDP tests."
  [address public-key offered selected]
  (let [{:keys [status out err]} (invoke address public-key offered)
        blocks (re-matches #"(?s)==== REQUEST ====\s*(.*?)==== RESPONSE ====\s*(.*?)==== RESULT ====\s*(.*)" out)]
    (is (= 0 status) err)
    (is (= (if (= offered selected) ""
               (format "Version fallback from 0x%08x to 0x%08x" offered selected))
           err))
    (when (is (some? blocks) "Expected request, response and result in order")
      (let [[request response result] (mapv edn/read-string (rest blocks))
            signed (response "SREP")
            versions (signed "VERS")]
        (is (= [(wire-text offered)] (request "VER")))
        (is (= 0 (request "TYPE")))
        (is (seq (request "SRV")))
        (is (= 1 (response "TYPE")))
        (is (seq (request "NONC")))
        (is (= (request "NONC") (response "NONC")))
        (is (= (wire-text selected) (signed "VER")))
        (is (some #{(wire-text selected)} versions))
        (when (= 1 selected) (is (not-any? #{"0"} versions)))
        (when (not= offered selected) (is (not-any? #{(wire-text offered)} versions)))
        (is (= selected (:response-version result)))
        (is (= (signed "MIDP") (:midp result)))))))

(defn- identity-and-responder []
  (let [key (sign/gen-ed25519-kp)
        certs (server/mint-new-certificate-map (.getPrivate key))]
    [(:b64 (sign/format-public-key (.getPublic key)))
     (fn [address packet timeout _deadline]
       (let [sent (udp/now-ns)
             {[reply] :replies} (server/respond {:request-bytes packet :cert-map certs})]
         {:sent-ns sent :timeout-ms timeout :reply {:from address :bytes reply}}))]))

(deftest signed-cli-exchanges
  ;; Keep real request construction, source checks, decoding and verification.
  (let [[public-key send] (identity-and-responder)]
    (with-redefs [udp/send-udp-once send]
      (check-exchange "127.0.0.1:2002" public-key draft draft)
      (check-exchange "127.0.0.1:5319" public-key 1 1))))

(deftest no-v1-fallback-for-p384
  (let [[_ send] (identity-and-responder)
        reply (:reply (send nil (request/make-request {:ver [1]}) 1000 nil))]
    (with-redefs [udp/send-udp (fn [_ _ {:keys [verify-response]}] (verify-response reply))]
      (let [{:keys [status out err]} (invoke "127.0.0.1:5319" p384-test-key 0x80000384)]
        (is (= 1 status))
        (is (empty? out))
        (is (str/includes? err "must match the P-384"))
        (is (not (str/includes? err "Version fallback")))))))

(defn- draft-only [send]
  ;; Restrict only the responder, leaving client verification untouched.
  (fn [addr packet timeout deadline]
    (with-redefs [config/supported-versions [draft]
                  config/supported-versions-set #{draft}]
      (send addr packet timeout deadline))))

(deftest verified-draft-fallback
  (let [[public-key send] (identity-and-responder)
        address "127.0.0.1:5319"
        peer {:version-no 1 :public-key public-key
              :addresses [{:protocol "udp" :address address}]}]
    (with-redefs [udp/send-udp-once (draft-only send)
                  config/ecosystem {"local" peer}]
      (testing "A v1-only offer reaches a draft-only server"
        (check-exchange address public-key 1 draft))
      (testing "A preset probe requires an exact match even when the CLI permits fallback"
        (let [output (with-out-str (is (false? (#'interop/probe! "local"))))]
          (is (str/includes? output "FAIL local Version fallback from 0x00000001 to 0x8000000c")))))))

(deftest invalid-rfc-response-is-never-printed
  (let [[public-key send] (identity-and-responder)
        sign-srep sig/sign-srep]
    ;; Use the draft context on an otherwise valid RFC reply. Exercise
    ;; verification once, without transport retries or a real clock.
    (with-redefs [udp/send-udp (fn [_ packet {:keys [verify-response]}]
                                 (verify-response (:reply (send nil packet 1000 nil))))
                  sig/sign-srep (fn [srep key _] (sign-srep srep key))]
      (let [{:keys [status out err]} (invoke "127.0.0.1:5319" public-key 1)]
        (is (= 1 status))
        (is (empty? out))
        (is (str/includes? err "Invalid exchange signature"))
        (is (not (str/includes? err "Version fallback")))))))
