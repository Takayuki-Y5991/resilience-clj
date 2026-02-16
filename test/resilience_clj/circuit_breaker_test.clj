(ns resilience-clj.circuit-breaker-test
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [clojure.core.async :as async]
   [resilience-clj.circuit-breaker :as cb]))

;; ---------------------------------------------------------------------------
;; ヘルパー
;; ---------------------------------------------------------------------------

(defn- succeeding-fn
  "常に成功する関数"
  [& _args]
  {:status 200 :body "ok"})

(defn- failing-fn
  "常に例外を投げる関数"
  [& _args]
  (throw (ex-info "connection refused" {:type :connection-error})))

(defn- value-failing-fn
  "例外ではなく失敗値を返す関数"
  [& _args]
  {:status 500 :body "internal server error"})

;; ---------------------------------------------------------------------------
;; 3.1 create — breaker の生成
;; ---------------------------------------------------------------------------

(deftest create-test
  (testing "デフォルト設定で breaker を生成できる"
    (let [breaker (cb/create {})]
      (is (map? breaker))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker)))

  (testing "カスタム設定で breaker を生成できる"
    (let [breaker (cb/create {:failure-threshold 3
                              :reset-timeout-ms  5000
                              :half-open-calls   2})]
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.2 status — 状態確認
;; ---------------------------------------------------------------------------

(deftest status-test
  (testing "初期状態は :closed"
    (let [breaker (cb/create {})]
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.3 wrap — 関数ラップ
;; ---------------------------------------------------------------------------

(deftest wrap-success-test
  (testing "成功時は元の関数の戻り値をそのまま返す"
    (let [breaker   (cb/create {})
          safe-call (cb/wrap breaker succeeding-fn)]
      (is (= {:status 200 :body "ok"} (safe-call)))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

(deftest wrap-exception-failure-test
  (testing "例外は常に失敗としてカウントされる"
    (let [breaker   (cb/create {:failure-threshold 2})
          safe-call (cb/wrap breaker failing-fn)]
      ;; 1回目の失敗
      (is (thrown? Exception (safe-call)))
      (is (= :closed (cb/status breaker)))
      ;; 2回目の失敗 → threshold 到達 → open
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      (cb/shutdown! breaker))))

(deftest wrap-value-failure-test
  (testing "failure? で戻り値ベースの失敗判定ができる"
    (let [breaker   (cb/create {:failure-threshold 2
                                :failure?          (fn [result]
                                                     (and (map? result)
                                                          (>= (:status result) 500)))})
          safe-call (cb/wrap breaker value-failing-fn)]
      (safe-call)
      (is (= :closed (cb/status breaker)))
      (safe-call)
      (is (= :open (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.4 circuit open 時の拒否
;; ---------------------------------------------------------------------------

(deftest circuit-open-rejection-test
  (testing "open 状態では呼び出しを拒否し plain data を返す"
    (let [breaker   (cb/create {:failure-threshold 1})
          safe-call (cb/wrap breaker failing-fn)]
      ;; open にする
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      ;; open 時は拒否
      (is (= {:resilience/rejected :circuit-open}
             (safe-call)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.5 reset! — 手動リセット
;; ---------------------------------------------------------------------------

(deftest reset!-test
  (testing "手動リセットで closed に戻る"
    (let [breaker   (cb/create {:failure-threshold 1})
          safe-call (cb/wrap breaker failing-fn)]
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      (cb/reset! breaker)
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.6 half-open 遷移（タイマーベース）
;; ---------------------------------------------------------------------------

(deftest half-open-transition-test
  (testing "reset-timeout 後に half-open に遷移する"
    (let [breaker   (cb/create {:failure-threshold 1
                                :reset-timeout-ms  100})
          safe-call (cb/wrap breaker failing-fn)]
      ;; open にする
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      ;; timeout 待ち
      (Thread/sleep 250)
      (is (= :half-open (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.7 half-open → closed（成功時）
;; ---------------------------------------------------------------------------

(deftest half-open-to-closed-test
  (testing "half-open で成功すると closed に戻る"
    (let [breaker       (cb/create {:failure-threshold 1
                                    :reset-timeout-ms  100
                                    :half-open-calls   1})
          call-count    (atom 0)
          flaky-fn      (fn [& _]
                          (if (< (swap! call-count inc) 2)
                            (throw (ex-info "fail" {}))
                            {:status 200}))
          safe-call     (cb/wrap breaker flaky-fn)]
      ;; 1回目: 失敗 → open
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      ;; timeout 待ち → half-open
      (Thread/sleep 250)
      (is (= :half-open (cb/status breaker)))
      ;; 3回目: 成功 → closed
      (is (= {:status 200} (safe-call)))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.8 half-open → open（失敗時）
;; ---------------------------------------------------------------------------

(deftest half-open-to-open-test
  (testing "half-open で失敗すると再び open に戻る"
    (let [breaker   (cb/create {:failure-threshold 1
                                :reset-timeout-ms  100
                                :half-open-calls   1})
          safe-call (cb/wrap breaker failing-fn)]
      ;; open にする
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      ;; timeout 待ち → half-open
      (Thread/sleep 250)
      (is (= :half-open (cb/status breaker)))
      ;; half-open で失敗 → open
      (is (thrown? Exception (safe-call)))
      (is (= :open (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 3.9 shutdown! — リソース解放
;; ---------------------------------------------------------------------------

(deftest shutdown!-test
  (testing "shutdown! 後も status は取得できる"
    (let [breaker (cb/create {})]
      (cb/shutdown! breaker)
      (is (= :closed (cb/status breaker)))))

  (testing "shutdown! は冪等である"
    (let [breaker (cb/create {})]
      (cb/shutdown! breaker)
      (cb/shutdown! breaker)
      (is (= :closed (cb/status breaker))))))

;; ---------------------------------------------------------------------------
;; 3.10 on-state-change コールバック
;; ---------------------------------------------------------------------------

(deftest on-state-change-test
  (testing "状態遷移時にコールバックが呼ばれる"
    (let [changes   (atom [])
          breaker   (cb/create {:failure-threshold 1
                                :on-state-change   (fn [old-status new-status]
                                                     (swap! changes conj [old-status new-status]))})
          safe-call (cb/wrap breaker failing-fn)]
      (is (thrown? Exception (safe-call)))
      (is (= [[:closed :open]] @changes))
      (cb/reset! breaker)
      (is (= [[:closed :open] [:open :closed]] @changes))
      (cb/shutdown! breaker))))
