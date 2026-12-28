(ns roughtime-client.loopback-test
  "Opt-in signed CLI exchanges against the sibling UDP server."
  (:require [clojure.test :refer [deftest is testing]]
            [roughtime-client.cli-exchange-test :refer [check-exchange]]
            [roughtime-protocol.config :as protocol]
            [roughtime-protocol.sign :as sign]
            [roughtime-server.config :as config]
            [roughtime-server.core :as server]
            [roughtime-server.keys :as keys]
            [roughtime-server.server-udp :as udp]))

(deftest signed-udp-cli
  (when (is (contains? protocol/supported-versions-set 1)
            "Use clojure -X:local-protocol:test:loopback with the RFC v1 protocol checkout")
    (let [key (sign/gen-ed25519-kp)
          public-key (:b64 (sign/format-public-key (.getPublic key)))
          cert (keys/mint-verified-certificate (.getPrivate key) public-key 3600)]
      (with-redefs [server/cert (atom cert)
                    config/config (constantly (config/parse! []))]
        (doseq [[bind host] [["127.0.0.1" "127.0.0.1"] ["::1" "[::1]"]]]
          (let [receiver (udp/run-server! bind 0)]
            (with-open [channel (:channel receiver)]
              (let [address (str host ":" (.getPort (.getLocalAddress channel)))
                    stop! (server/launch-pipeline! receiver)]
                (try
                  (doseq [version [1 0x8000000c]]
                    (testing (str address " with version " version)
                      (check-exchange address public-key version version)))
                  (finally (stop!)))))))))))
