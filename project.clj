(defproject org.clojars.konkon/resilience-clj "0.2.0"
  :description "Resilience patterns for Clojure — Circuit Breaker & Retry"
  :url "https://github.com/Takayuki-Y5991/resilience-clj"
  :license {:name "MIT"
            :url "https://opensource.org/licenses/MIT"}
  :dependencies [[org.clojure/clojure "1.12.8"]
                 [org.clojure/core.async "1.9.865"]]
  :profiles {:dev {:dependencies [[org.clojure/test.check "1.1.3"]]
                   :plugins [[lein-cloverage "1.2.4"]]}}
  :cloverage {:fail-threshold 90}
  :min-lein-version "2.0.0"
  :deploy-repositories [["clojars" {:url "https://clojars.org/repo"
                                    :username :env/clojars_username
                                    :password :env/clojars_password
                                    :sign-releases false}]]
  :aliases {"publish" ["deploy" "clojars"]}
  :scm {:name "git"
        :url "https://github.com/Takayuki-Y5991/resilience-clj"})
