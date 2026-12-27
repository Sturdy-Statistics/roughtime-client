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
