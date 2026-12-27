(ns roughtime-client.chain-test
  (:require [clojure.test :refer [deftest is testing]]
            [roughtime-client.chain :as chain]
            [roughtime-protocol.client-udp :as udp]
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

(deftest reconstruct-signed-links
  (let [key (sign/gen-ed25519-kp)
        cert (server/mint-new-certificate-map (.getPrivate key))
        pub (u/bytes->b64 (sign/public-key->raw-pub32 (.getPublic key)))
        servers (mapv #(hash-map :name "offline" :public-key pub :version-no % :msg-size 1024)
                      [0x8000000c 0 0x80000008])
        initial (byte-array (range 32))
        draws (atom 0)]
    (with-redefs [udp/send-udp (fn [_ packet _]
                                 {:bytes (server/respond {:request-bytes packet :cert-map cert})})
                  u/gen-nonce (fn [& {:keys [len] :or {len 32}}]
                                (byte-array len (byte (swap! draws inc))))]
      (let [entries (:chain (#'chain/run-chained-requests servers initial))]
        (is (= 3 (count entries)))
        (is (= 2 @draws))
        (is (nil? (:rand (first entries))))
        (is (u/bytes= initial (get-in entries [0 :exchange :request "NONC"])))
        ;; Recompute from the complete signed packet, including any header.
        ;; The next server determines the nonce length.
        (doseq [[i length] [[1 64] [2 32]]]
          (let [packet (get-in entries [(dec i) :exchange :resp-bytes :bytes])
                expected-rand (byte-array 32 (byte i))
                md (MessageDigest/getInstance "SHA-512")]
            (.update md ^bytes packet)
            (is (= (vec expected-rand) (vec (:rand (entries i)))))
            (is (= (take length (.digest md ^bytes expected-rand))
                   (seq (get-in entries [i :exchange :request "NONC"]))))))))))
