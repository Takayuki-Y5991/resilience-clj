(ns resilience-clj.timeout-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [resilience-clj.timeout :as timeout]))

;; ---------------------------------------------------------------------------
;; ヘルパー
;; ---------------------------------------------------------------------------

(defn- fast-fn [& _args]
  {:status 200 :body "ok"})

(defn- slow-fn [& _args]
  (Thread/sleep 5000)
  {:status 200 :body "ok"})

;; ---------------------------------------------------------------------------
;; 7.1 wrap — 基本ラップ
;; ---------------------------------------------------------------------------

(deftest wrap-success-test
  (testing "タイムアウト内に完了すれば戻り値をそのまま返す"
    (let [safe (timeout/wrap fast-fn {:timeout-ms 1000})]
      (is (= {:status 200 :body "ok"} (safe)))))
  (testing "以前のタイムアウト判定用キーワードもそのまま返す"
    (let [safe (timeout/wrap (constantly :resilience-clj.timeout/timed-out) {})]
      (is (= :resilience-clj.timeout/timed-out (safe))))))

(deftest wrap-no-retry-on-success-test
  (testing "成功時は1回だけ呼ばれる"
    (let [call-count (atom 0)
          f          (fn [& _] (swap! call-count inc) {:status 200})
          safe       (timeout/wrap f {:timeout-ms 1000})]
      (safe)
      (is (= 1 @call-count)))))

;; ---------------------------------------------------------------------------
;; 7.2 タイムアウト時の拒否
;; ---------------------------------------------------------------------------

(deftest wrap-timeout-rejection-test
  (testing "タイムアウト時は {:resilience/rejected :timeout} を返す"
    (let [safe (timeout/wrap slow-fn {:timeout-ms 50})]
      (is (= {:resilience/rejected :timeout} (safe))))))

;; ---------------------------------------------------------------------------
;; 7.3 引数の透過
;; ---------------------------------------------------------------------------

(deftest args-passthrough-test
  (testing "引数が元の関数にそのまま渡される"
    (let [f    (fn [a b] (+ a b))
          safe (timeout/wrap f {:timeout-ms 1000})]
      (is (= 5 (safe 2 3))))))

;; ---------------------------------------------------------------------------
;; 7.4 例外の透過
;; ---------------------------------------------------------------------------

(deftest exception-passthrough-test
  (testing "元の関数が例外を投げた場合はそのまま再 throw する"
    (let [f    (fn [& _] (throw (ex-info "boom" {:type :test})))
          safe (timeout/wrap f {:timeout-ms 1000})]
      (is (thrown-with-msg? Exception #"boom" (safe)))))
  (testing "ExecutionException に包まれず、元の例外型と ex-data が保持される"
    (let [f    (fn [& _] (throw (ex-info "boom" {:code 42})))
          safe (timeout/wrap f {:timeout-ms 1000})]
      (try
        (safe)
        (is false "should have thrown")
        (catch clojure.lang.ExceptionInfo e
          (is (= {:code 42} (ex-data e))))))))

;; ---------------------------------------------------------------------------
;; 7.5 デフォルト設定
;; ---------------------------------------------------------------------------

(deftest default-config-test
  (testing "デフォルトの timeout-ms で動作する"
    (let [safe (timeout/wrap fast-fn {})]
      (is (= {:status 200 :body "ok"} (safe))))))

;; ---------------------------------------------------------------------------
;; 7.6 拒否レスポンスの統一形式
;; ---------------------------------------------------------------------------

(deftest rejection-format-test
  (testing "拒否レスポンスは :resilience/rejected namespaced keyword を使う"
    (let [safe   (timeout/wrap slow-fn {:timeout-ms 50})
          result (safe)]
      (is (contains? result :resilience/rejected))
      (is (= :timeout (:resilience/rejected result))))))
