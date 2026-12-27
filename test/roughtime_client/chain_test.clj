(ns roughtime-client.chain-test
  (:require [clojure.test :refer [deftest is testing]]
            [roughtime-client.chain :as chain]))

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
