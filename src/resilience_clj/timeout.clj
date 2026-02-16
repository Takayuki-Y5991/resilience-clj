(ns resilience-clj.timeout
  (:require [resilience-clj.rejected :as rejected]))

;; ---------------------------------------------------------------------------
;; デフォルト設定
;; ---------------------------------------------------------------------------

(def ^:private defaults
  {:timeout-ms 5000})

;; ---------------------------------------------------------------------------
;; 公開 API
;; ---------------------------------------------------------------------------

(defn wrap
  "関数 f をタイムアウトでラップする。
   timeout-ms 以内に完了しなければ {:resilience/rejected :timeout} を返す。
   future + deref で実現。core.async 不要。
   opts:
     :timeout-ms — タイムアウト ms (default: 5000)"
  [f opts]
  (let [config (merge defaults opts)]
    (fn [& args]
      (let [fut    (future (apply f args))
            result (deref fut (:timeout-ms config) ::timed-out)]
        (if (= result ::timed-out)
          (do (future-cancel fut)
              (rejected/reject :timeout))
          result)))))
