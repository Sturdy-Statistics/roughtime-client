(ns roughtime-client.core
  (:gen-class)
  (:require
   [clojure.pprint :refer [pprint]]
   [roughtime-protocol.tlv      :as tlv]
   [roughtime-client.cli        :as cli]
   [roughtime-client.request    :as rq]
   [roughtime-client.chain      :as ch]))

(set! *warn-on-reflection* true)

(defn process-request
  [cfg server-map]
  (let [{:keys [ok? exchange error results]} (rq/run-single-request
                                              server-map
                                              {:nonce nil})]

    (when ok?
      (when (:print-request cfg)
        (println "==== REQUEST ====")
        (pprint (tlv/print-rt-message-recursive (:request exchange)))
        (println))
      (when (:print-response cfg)
        (println "==== RESPONSE ====")
        (pprint (tlv/print-rt-message-recursive (:parsed exchange)))
        (println))
      (let [{:keys [print-request print-response]} cfg]
        (when (or print-request print-response)
          (println "==== RESULT ====")))
      (pprint results))

    (when-not ok?
      (binding [*out* *err*]
        (println (ex-message error))
        (when-let [data (not-empty (ex-data error))]
          (pprint data))))
    ok?))

(defn process-chain []
  (let [result (ch/run-chained-request-default)]
    (ch/print-result! result)
    (case (:status result)
      :consistent 0
      :failed 1
      :inconsistent 2)))

(defn run-cli
  "Run one invocation and return its exit status."
  [argv]
  (let [cfg (try (cli/parse argv)
                 (catch clojure.lang.ExceptionInfo ex {:error ex}))]
    (cond
      (:error cfg) (do (binding [*out* *err*] (println (ex-message (:error cfg)))) 1)
      (:help cfg) (do (println (cli/usage cli/spec)) 0)
      (:chain cfg) (do (println "Running chain script; ignoring all other options.\n")
                       (process-chain))
      :else (if (process-request cfg (:server cfg)) 0 1))))

(defn -main [& argv]
  (let [status (run-cli (vec argv))]
    (when-not (zero? status)
      (System/exit status))))
