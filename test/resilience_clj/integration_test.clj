(ns resilience-clj.integration-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [resilience-clj.circuit-breaker :as cb]
   [resilience-clj.retry :as retry]))

;; ---------------------------------------------------------------------------
;; ヘルパー
;; ---------------------------------------------------------------------------

(defn- make-flaky-fn
  "最初の n 回は例外を投げ、その後は成功する関数を返す"
  [fail-count]
  (let [counter (atom 0)]
    (fn [& _args]
      (if (< (swap! counter inc) (inc fail-count))
        (throw (ex-info "temporary failure" {:attempt @counter}))
        {:status 200 :body "ok"}))))

;; ---------------------------------------------------------------------------
;; 6.1 CB + Retry 組み合わせ: retry で回復
;; ---------------------------------------------------------------------------

(deftest cb-retry-recovery-test
  (testing "retry が先に適用され、リトライで回復すれば CB は失敗をカウントしない"
    (let [breaker   (cb/create {:failure-threshold 2})
          flaky     (make-flaky-fn 2)
          resilient (-> flaky
                        (retry/wrap {:max-attempts 3 :backoff-ms 1})
                        (->> (cb/wrap breaker)))]
      (is (= {:status 200 :body "ok"} (resilient)))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 6.2 CB + Retry 組み合わせ: retry でも回復できず CB が open
;; ---------------------------------------------------------------------------

(deftest cb-retry-open-test
  (testing "retry でも回復できない場合、CB が失敗をカウントして open になる"
    (let [breaker     (cb/create {:failure-threshold 2})
          always-fail (fn [& _] (throw (ex-info "fail" {})))
          resilient   (-> always-fail
                          (retry/wrap {:max-attempts 2 :backoff-ms 1})
                          (->> (cb/wrap breaker)))]
      ;; 1回目: retry 2回 → 失敗 → CB failures=1
      (is (thrown? Exception (resilient)))
      (is (= :closed (cb/status breaker)))
      ;; 2回目: retry 2回 → 失敗 → CB failures=2 → open
      (is (thrown? Exception (resilient)))
      (is (= :open (cb/status breaker)))
      ;; 3回目: CB が open なので即拒否
      (is (= {:resilience/rejected :circuit-open} (resilient)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 6.3 CB open 時は retry しない
;; ---------------------------------------------------------------------------

(deftest cb-open-no-retry-test
  (testing "CB が open の場合、retry は実行されない（関数自体が呼ばれない）"
    (let [breaker    (cb/create {:failure-threshold 1})
          call-count (atom 0)
          f          (fn [& _]
                       (swap! call-count inc)
                       (throw (ex-info "fail" {})))
          resilient  (-> f
                         (retry/wrap {:max-attempts 3 :backoff-ms 1})
                         (->> (cb/wrap breaker)))]
      ;; open にする
      (is (thrown? Exception (resilient)))
      (is (= :open (cb/status breaker)))
      (let [before @call-count]
        ;; open 時は即拒否、f は呼ばれない
        (is (= {:resilience/rejected :circuit-open} (resilient)))
        (is (= before @call-count)))
      (cb/shutdown! breaker))))

;; ---------------------------------------------------------------------------
;; 6.4 組み合わせの順序: wrap の順序が正しいことを確認
;; ---------------------------------------------------------------------------

(deftest composition-order-test
  (testing "cb/wrap を外側にすることで、retry を含めた全体の成功/失敗を CB が監視する"
    (let [breaker   (cb/create {:failure-threshold 3})
          ;; 毎回2回失敗して3回目で成功する関数
          make-fn   (fn [] (make-flaky-fn 2))
          resilient (fn []
                      (let [f (make-fn)]
                        (-> f
                            (retry/wrap {:max-attempts 3 :backoff-ms 1})
                            (->> (cb/wrap breaker)))))]
      ;; 3回とも retry で回復 → CB は closed のまま
      (is (= {:status 200 :body "ok"} ((resilient))))
      (is (= {:status 200 :body "ok"} ((resilient))))
      (is (= {:status 200 :body "ok"} ((resilient))))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))


;; ---------------------------------------------------------------------------
;; Timeout 統合
;; ---------------------------------------------------------------------------

(require '[resilience-clj.timeout :as timeout])
(require '[resilience-clj.rejected :as rejected])

;; ---------------------------------------------------------------------------
;; 6.5 CB + Retry + Timeout 組み合わせ
;; ---------------------------------------------------------------------------

(deftest cb-retry-timeout-composition-test
  (testing "Timeout + Retry + CB の合成チェーンが正しく動作する"
    (let [breaker   (cb/create {:failure-threshold 2})
          slow-fn   (fn [& _] (Thread/sleep 5000) {:status 200})
          resilient (-> slow-fn
                        (timeout/wrap {:timeout-ms 50})
                        (retry/wrap {:max-attempts 2
                                     :backoff-ms   1
                                     :retry?       rejected/rejected?})
                        (->> (cb/wrap breaker)))]
      ;; timeout → retry で retry? が true → 全部 timeout → 最終的に rejected を返す
      ;; CB は例外ではないので failure? のデフォルト (constantly false) で失敗カウントしない
      (let [result (resilient)]
        (is (rejected/rejected? result))
        (is (= :timeout (rejected/reason result))))
      (is (= :closed (cb/status breaker)))
      (cb/shutdown! breaker))))

(deftest cb-retry-timeout-with-failure-detection-test
  (testing "CB の failure? で rejected を失敗とみなせば open になる"
    (let [breaker   (cb/create {:failure-threshold 1
                                :failure?          rejected/rejected?})
          slow-fn   (fn [& _] (Thread/sleep 5000) {:status 200})
          resilient (-> slow-fn
                        (timeout/wrap {:timeout-ms 50})
                        (->> (cb/wrap breaker)))]
      ;; timeout → CB が failure? で失敗カウント → open
      (let [result (resilient)]
        (is (= :timeout (rejected/reason result))))
      (is (= :open (cb/status breaker)))
      ;; open 時は即拒否
      (is (= :circuit-open (rejected/reason (resilient))))
      (cb/shutdown! breaker))))
