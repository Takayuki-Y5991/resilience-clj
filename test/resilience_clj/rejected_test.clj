(ns resilience-clj.rejected-test
  (:require
   [clojure.test :refer [deftest is testing]]
   [resilience-clj.rejected :as rejected]))

;; ---------------------------------------------------------------------------
;; 8.1 rejected? — 拒否判定
;; ---------------------------------------------------------------------------

(deftest rejected?-test
  (testing "拒否レスポンスを判定できる"
    (is (true? (rejected/rejected? {:resilience/rejected :circuit-open})))
    (is (true? (rejected/rejected? {:resilience/rejected :timeout}))))
  (testing "通常の値は拒否ではない"
    (is (false? (rejected/rejected? {:status 200})))
    (is (false? (rejected/rejected? nil)))
    (is (false? (rejected/rejected? "hello")))
    (is (false? (rejected/rejected? 42)))))

;; ---------------------------------------------------------------------------
;; 8.2 reason — 拒否理由の取得
;; ---------------------------------------------------------------------------

(deftest reason-test
  (testing "拒否理由を取得できる"
    (is (= :circuit-open (rejected/reason {:resilience/rejected :circuit-open})))
    (is (= :timeout (rejected/reason {:resilience/rejected :timeout}))))
  (testing "拒否でない場合は nil"
    (is (nil? (rejected/reason {:status 200})))
    (is (nil? (rejected/reason nil)))))

;; ---------------------------------------------------------------------------
;; 8.3 reject — 拒否レスポンスの生成
;; ---------------------------------------------------------------------------

(deftest reject-test
  (testing "拒否レスポンスを生成できる"
    (is (= {:resilience/rejected :circuit-open} (rejected/reject :circuit-open)))
    (is (= {:resilience/rejected :timeout} (rejected/reject :timeout)))
    (is (= {:resilience/rejected :bulkhead-full} (rejected/reject :bulkhead-full)))))
