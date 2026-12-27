(ns roughtime-client.cli-test
  (:require [clojure.test :refer [deftest is testing]]
            [roughtime-client.core :as core]
            [roughtime-client.request :as request]
            [roughtime-protocol.config :refer [ecosystem]]))

(def ^:private public-key (:public-key (ecosystem "int08h")))

(defn- selected-server [& args]
  ;; Capture the final argument at the request boundary. Never send a packet.
  (let [selected (atom nil)]
    (with-redefs [request/run-single-request
                  (fn [server & _]
                    (reset! selected server)
                    {:ok? true :results {}})]
      (with-out-str (is (zero? (core/run-cli (vec args))))))
    @selected))

(deftest named-server-precedence
  (let [cloudflare (ecosystem "Cloudflare")]
    (testing "Preset values survive when the option is absent"
      (is (= cloudflare (selected-server ":server-name" "Cloudflare")))
      (is (= 1012 (:msg-size cloudflare))))
    (testing "Explicit global default overrides a different preset value"
      (is (= (assoc cloudflare :msg-size 1024)
             (selected-server "-s" "Cloudflare" "-n" "1024"))))
    (testing "A loopback override keeps the preset identity"
      (is (= (assoc cloudflare :addresses [{:protocol "udp" :address "127.0.0.1:2002"}])
             (selected-server ":s" "Cloudflare" ":a" "127.0.0.1:2002"))))
    (testing "Apply all explicit fields together"
      (let [server (selected-server "--server-name" "Cloudflare"
                                    "--protocol" "UDP" "--address" "localhost:8123"
                                    "--version-no" "0x8000000c" "--public-key" public-key
                                    "--msg-size" "1536")]
        (is (= [{:protocol "udp" :address "localhost:8123"}] (:addresses server)))
        (is (= public-key (:public-key server)))
        (is (= 0x8000000c (:version-no server)))
        (is (= 1536 (:msg-size server)))))))

(deftest manual-server-defaults
  (let [server (selected-server ":version-no" "0" ":public-key" public-key
                                ":address" "localhost:2002")]
    (is (= {:version-no 0 :public-key public-key :msg-size 1024
            :addresses [{:protocol "udp" :address "localhost:2002"}]}
           server))))

(defn- invoke [argv]
  (let [out (java.io.StringWriter.)
        err (java.io.StringWriter.)
        calls (atom [])
        status (with-redefs [request/run-single-request (fn [server & _]
                                                          (swap! calls conj server)
                                                          {:ok? true :results {}})
                             core/process-chain (fn [] (swap! calls conj :chain) 0)]
                 (binding [*out* out *err* err]
                   (core/run-cli argv)))]
    {:status status :calls @calls :out (str out) :err (str err)}))

(defn- rejected [args diagnostic]
  (testing (pr-str args)
    (let [{:keys [status calls out err]} (invoke args)]
      (is (= 1 status))
      (is (empty? calls))
      (is (empty? out))
      (is (re-find diagnostic err)))))

(deftest udp-only
  (doseq [args [[":server-name" "Cloudflare" ":protocol" "tcp"]
                ["-s" "int08h" "-p" "TCP"]
                [":protocol" "tcp" ":public-key" public-key
                 ":address" "127.0.0.1:2002" ":version-no" "0"]
                [":server-name" "int08h" ":protocol" "https"]]]
    (rejected args #"UDP only"))
  (is (= "udp" (get-in (selected-server "-s" "int08h" "-p" "uDp")
                        [:addresses 0 :protocol]))))

(deftest address-validation
  (doseq [address ["localhost:0" "localhost:65536" "localhost:abc" "localhost:123:4"
                   "127.0.0.999:2" "2001:1234::1:2002" "[::1:2002" "host]:22"
                   "user@host:123" "host:123/" "host:1234?abc"]]
    (rejected [":server-name" "int08h" ":address" address] #"Invalid UDP address"))
  (doseq [address ["time.example:65535" "127.0.0.1:1"]]
    (is (= address (get-in (selected-server "-s" "int08h" "-a" address)
                           [:addresses 0 :address]))))
  (let [args ["-s" "int08h" "-a" "[::1]:2002"]]
    (if (ns-resolve 'roughtime-protocol.client-udp 'parse-address)
      (is (= "[::1]:2002" (get-in (apply selected-server args) [:addresses 0 :address])))
      (rejected args #"IPv6.*0\.2\.1"))))

(deftest validate-preset-destinations
  (let [preset (ecosystem "int08h")
        tcp {:protocol "tcp" :address "ignored:1234"}]
    (with-redefs [ecosystem {"mixed" (update preset :addresses #(cons tcp %))
                             "tcp" (assoc preset :addresses [tcp])
                             "broken" (assoc-in preset [:addresses 0 :address] "local:0")}]
      (is (= preset (selected-server "-s" "mixed")))
      (rejected ["-s" "tcp"] #"UDP")
      (rejected ["-s" "broken"] #"Invalid UDP address"))))
