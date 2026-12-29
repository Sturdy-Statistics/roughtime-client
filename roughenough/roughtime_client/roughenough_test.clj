(ns roughtime-client.roughenough-test
  "Opt-in CLI exchanges with the Rust P-384 server on IPv4 loopback."
  (:require [clojure.test :refer [deftest is testing]]
            [roughtime-client.cli-exchange-test :refer [check-exchange invoke p384-test-key]]
            [roughtime-protocol.client :as client])
  (:import (java.net DatagramSocket InetAddress)
           (java.util.concurrent TimeUnit)))

;; Another valid pin from Roughenough's p384-vectors.json (the 0x2a test seed).
(def ^:private other-key
  "A0kXoI4o8sWRn2DG/7+cQSxgLQ6M1Codt1Cr5ERx0SqlcN6meCCyFthCjiquQMD8ygAAAA==")

(defn- start-server [port]
  (let [binary (or (System/getenv "ROUGHENOUGH_SERVER")
                   (throw (ex-info "Set ROUGHENOUGH_SERVER to the Rust server binary" {})))
        builder (ProcessBuilder. [binary "--interface" "127.0.0.1" "--port" (str port)
                                  "--num-threads" "1" "--seed-backend" "memory"
                                  "--insecure-zero-seed" "--quiet"])]
    ;; Do not inherit any server configuration, especially seed or key settings.
    (.clear (.environment builder))
    (.start (.inheritIO builder))))

(deftest signed-p384-udp
  (let [port (with-open [socket (DatagramSocket. 0 (InetAddress/getByName "127.0.0.1"))]
               (.getLocalPort socket))
        address (str "127.0.0.1:" port)
        server (start-server port)]
    (try
      (testing "default 1036-byte CLI request, with normal retries during startup"
        (check-exchange address p384-test-key 0x80000384 0x80000384))
      (testing "Roughenough silently drops requests with the wrong SRV"
        (let [{:keys [status out err]} (invoke address other-key 0x80000384)]
          (is (= 1 status))
          (is (empty? out))
          (is (re-find #"No UDP response received" err))))
      (testing "minimum framed request and independent verification of the pin"
        (let [exchange (client/make-request
                        {:addresses [{:protocol "udp" :address address}]
                         :version-no 0x80000384 :msg-size 1012
                         :public-key-type "ecdsa-p384" :public-key p384-test-key})]
          (is (= 1024 (count (:request-bytes exchange))))
          (is (= 500 (count (get-in exchange [:resp-bytes :bytes]))))
          (is (= 0x80000384 (:response-version (client/process-time exchange))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid delegation signature"
                                (client/validate-response
                                 (assoc-in exchange [:server-map :public-key] other-key))))))
      (finally
        (.destroy server)
        (when-not (.waitFor server 3 TimeUnit/SECONDS)
          (.waitFor (.destroyForcibly server)))))))
