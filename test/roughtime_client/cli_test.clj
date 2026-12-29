(ns roughtime-client.cli-test
  (:require [clojure.test :refer [deftest is testing]]
            [roughtime-client.core :as core]
            [roughtime-client.cli-exchange-test :refer [p384-test-key]]
            [roughtime-client.request :as request]
            [roughtime-protocol.config :refer [ecosystem supported-versions]]
            [roughtime-protocol.util :as u]))

(def ^:private public-key (:public-key (ecosystem "int08h")))
(def ^:private short-draft (assoc (ecosystem "SturdyStatistics") :msg-size 1012))

(defn- selected-server [& args]
  ;; Capture the final argument at the request boundary. Never send a packet.
  (let [selected (atom nil)]
    (with-redefs [request/run-single-request
                  (fn [server & _]
                    (reset! selected server)
                    {:ok? true :results {:response-version (:version-no server)}})]
      (with-out-str (is (zero? (core/run-cli (vec args))))))
    @selected))

(deftest named-server-precedence
  (with-redefs [ecosystem {"short" short-draft}]
    (testing "Preset values survive when the option is absent"
      (is (= short-draft (selected-server ":server-name" "short"))))
    (testing "Explicit global default overrides a different preset value"
      (is (= (assoc short-draft :msg-size 1024)
             (selected-server "-s" "short" "-n" "1024"))))
    (testing "A loopback override keeps the preset identity"
      (is (= (assoc short-draft :addresses [{:protocol "udp" :address "127.0.0.1:2002"}])
             (selected-server ":s" "short" ":a" "127.0.0.1:2002"))))
    (testing "Apply all explicit fields together"
      (let [server (selected-server "--server-name" "short"
                                    "--protocol" "UDP" "--address" "localhost:8123"
                                    "--version-no" "1" "--public-key" public-key
                                    "--msg-size" "1536")]
        (is (= [{:protocol "udp" :address "localhost:8123"}] (:addresses server)))
        (is (= public-key (:public-key server)))
        (is (= 1 (:version-no server)))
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
                                                          {:ok? true :results {:response-version (:version-no server)}})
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

(deftest cloudflare-google-only
  (rejected ["-s" "Cloudflare"] #"server-name")
  (is (= 0 (:version-no (selected-server "-s" "Cloudflare-goog"))))
  (let [help (:out (invoke ["--help"]))]
    (is (= ["Cloudflare-goog"] (re-seq #"Cloudflare[\w-]*" help)))))

(deftest udp-only
  (doseq [args [[":server-name" "Cloudflare-goog" ":protocol" "tcp"]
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
  (doseq [address ["time.example:65535" "127.0.0.1:1" "[::1]:2002"]]
    (is (= address (get-in (selected-server "-s" "int08h" "-a" address)
                           [:addresses 0 :address])))))

(deftest validate-preset-destinations
  (let [preset (ecosystem "int08h")
        tcp {:protocol "tcp" :address "ignored:1234"}]
    (with-redefs [ecosystem {"mixed" (update preset :addresses #(cons tcp %))
                             "tcp" (assoc preset :addresses [tcp])
                             "broken" (assoc-in preset [:addresses 0 :address] "local:0")}]
      (is (= preset (selected-server "-s" "mixed")))
      (rejected ["-s" "tcp"] #"UDP")
      (rejected ["-s" "broken"] #"Invalid UDP address"))))

(deftest strict-command-line
  (doseq [args [[":server-name" "int08h" ":msg-sze" "1024"]
                ["-s" "int08h" "--typo"]
                ["--chain" "--typo"]]]
    (rejected args #"Unknown option"))
  (doseq [args [["-s" "int08h" "extra"] ["--chain" "--" "extra"]
                ["-s" "int08h" "--print-response" "maybe"]]]
    (rejected args #"Unexpected argument"))
  (rejected ["--server-name" "missing"] #"server-name")
  (doseq [args [[] [":version-no" "0"] ["-a" "127.0.0.1:2002" "-k" public-key]]]
    (rejected args #"--server-name.*--version-no.*--public-key.*--address"))
  (doseq [flag ["--version-no" "--address" "--protocol" "--public-key" "--msg-size"]]
    (rejected ["-s" "int08h" flag] (re-pattern flag))))

(deftest inline-options
  (rejected ["--chain="] #"--chain")
  (rejected ["--chain=--chain"] #"--chain")
  (rejected ["--chain=true=no"] #"Unexpected argument")
  (rejected ["-s" "int08h" "--msg-size=1024=ignored"] #"--msg-size")
  (let [server (selected-server "--server-name=Cloudflare-goog" "--msg-size=1536"
                                (str "--public-key=" public-key))]
    (is (= 1536 (:msg-size server)))
    (is (= public-key (:public-key server)))))

(deftest wire-versions
  (doseq [version supported-versions]
    (is (= version (:version-no (selected-server "-s" "int08h" "-V" (str version))))))
  (doseq [version ["12" "0x80000007" "4294967296"]]
    (rejected ["-s" "int08h" "-V" version] #"Unsupported.*version-no"))
  (doseq [version ["not-hex" "0xffffffffffffffffffffffff" "0x"]]
    (rejected ["-s" "int08h" "-V" version] #"invalid value for --version-no")))

(deftest typed-version-examples
  (let [{:keys [out calls]} (invoke ["--help"])]
    (is (empty? calls))
    (is (re-find #"HOST:2002 .*--version-no 0x8000000c" out))
    (is (re-find #"RFC 10049 v1" out))
    (is (re-find #"HOST:5319 .*--version-no 1\b" out))
    (let [server (selected-server "--server-name" "SturdyStatistics"
                                  "--version-no" "1" "--address" "[::1]:5319")]
      (is (= 1 (:version-no server)))
      (is (= (:public-key (ecosystem "SturdyStatistics")) (:public-key server)))
      (is (= [{:protocol "udp" :address "[::1]:5319"}] (:addresses server))))))

(deftest experimental-p384
  (let [address "127.0.0.1:5319"
        peer {:public-key-type "ecdsa-p384" :public-key p384-test-key
              :version-no 0x80000384 :msg-size 1024
              :addresses [{:protocol "udp" :address address}]}]
    (is (re-find #"P-384.*0x80000384" (:out (invoke ["--help"]))))
    (doseq [version ["0x80000384" "2147484548"]]
      (is (= peer (selected-server "--address" address "--version-no" version
                                   (str "--public-key=" p384-test-key)))))
    (is (= (assoc peer :msg-size 1012)
           (selected-server "-a" address "-V" "0x80000384" "-k" p384-test-key "-n" "1012")))
    (doseq [bad [public-key (u/bytes->b64 (byte-array 52))]]
      (rejected ["-a" address "-V" "0x80000384" "-k" bad] #"public-key.*52 bytes"))
    (rejected ["-a" address "-V" "1" "-k" p384-test-key] #"public-key.*32 bytes")
    (rejected ["-s" "int08h" "-V" "0x80000384" "-k" p384-test-key] #"requires an ecdsa-p384")
    (testing "A named P-384 query keeps its signing scheme across overrides"
      (let [preset (ecosystem "SturdyStatistics-p384")]
        (is (= preset (selected-server ":server-name" "SturdyStatistics-p384")))
        (is (= (assoc preset :addresses (:addresses peer))
               (selected-server "-s" "SturdyStatistics-p384" "-a" address))))
      (rejected ["-s" "SturdyStatistics-p384" "-V" "1" "-k" public-key] #"requires an ed25519"))))

(deftest raw-public-keys
  (doseq [key ["not base64!" "" "AA==" (u/bytes->b64 (byte-array 31)) (u/bytes->b64 (byte-array 33))]]
    (rejected [":server-name" "int08h" ":public-key" key] #"public-key.*32 bytes"))
  (testing "A 32-byte value must also decode as an Ed25519 public key"
    (rejected ["-s" "int08h" "-V" "0" "-k" (u/bytes->b64 (byte-array 32))]
              #"public-key.*Ed25519")))

(deftest advertised-presets-reach-the-request-boundary
  (let [names #{"Cloudflare-goog" "int08h" "int08h-goog" "roughtime.se" "roughtime.se-v1"
                "SturdyStatistics" "SturdyStatistics-goog" "SturdyStatistics-v1" "SturdyStatistics-p384"
                "TXRyan" "TXRyan-goog" "TXRyan-v1" "TimeNL" "Alastyr" "GNPK"
                "teax" "teax-v1" "Inutile-FR" "Inutile-ES" "Inutile-UK" "Inutile-US" "Inutile-US-v1"}
        advertised (set (re-seq #"[\w.-]+" (:out (invoke ["--help"]))))]
    (is (= names (set (keys ecosystem))))
    (doseq [name names]
      (testing name
        (is (contains? advertised name))
        (let [{:keys [status calls]} (invoke ["--server-name" name])]
          (is (zero? status))
          (is (= [(ecosystem name)] calls)))))))

(deftest message-size-follows-effective-version
  (doseq [[v size] [["0" "1024"] ["0" "2048"] ["0x8000000c" "1012"] ["0x8000000c" "2048"]]]
    (is (= (parse-long size)
           (:msg-size (selected-server "-s" "Cloudflare-goog" "-V" v "-n" size)))))
  (testing "A Google override inherits the 1012-byte preset unless a size is supplied"
    (with-redefs [ecosystem {"short" short-draft}]
      (rejected ["-s" "short" "-V" "0"] #"msg-size.*1024")
      (is (= 1024 (:msg-size (selected-server "-s" "short" "-V" "0" "-n" "1024"))))))
  (doseq [size ["0" "-4" "1008" "1013" "2052" "999999999" "bad" "1024.0"]]
    (rejected ["-s" "int08h" "-n" size] #"msg-size")))

(deftest exclusive-chain-mode
  (doseq [options [[":server-name" "int08h"] [":address" "127.0.0.1:2002"]
                   [":protocol" "udp"] [":msg-size" "1024"] [":print-request"]
                   [":version-no" "0"] [":public-key" public-key] [":print-response"]]]
    (rejected (into [":chain"] options) #"--chain.*alone"))
  (let [{:keys [status calls out err]} (invoke ["--chain"])]
    (is (= 0 status))
    (is (= [:chain] calls))
    (is (empty? err))
    (is (not (re-find #"ignoring" out)))))

(deftest help-is-offline
  (doseq [flag ["--help" "-h" ":help" ":h"]]
    (let [{:keys [status calls out err]} (invoke [flag])]
      (is (= 0 status))
      (is (empty? calls))
      (is (empty? err))
      (is (re-find #"--help" out))
      (is (re-find #"UDP only" out))
      (is (re-find #"--chain" out)))))
