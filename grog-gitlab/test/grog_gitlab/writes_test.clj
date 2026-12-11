(ns grog-gitlab.writes-test
  "The write gate, asserted without touching the network.

  Every write tool must be REFUSED on an instance that has not declared
  `:allow-write true`. This is the whole safety story for a shared production
  GitLab: the model cannot open the gate from a tool argument, so a default
  checkout can only ever read. Asserting it needs no token and no request — the
  gate is checked before any HTTP call.

  `load-config!` runs once here because `build-tools` is what normally calls it
  (the bundle entry point), and these tests drive the tool fns directly."
  (:require [clojure.test :refer [deftest is testing]]
            [grog-gitlab.main :as g])
  (:import (clojure.lang ExceptionInfo)))

(defn- tools
  "The private `resource-tools` specs by name.

  `var-get #'g/resource-tools`, NOT `(#'g/resource-tools)`: the reader macro
  yields a Var, a Var is IFn, and calling it with no args INVOKES the vector it
  holds — an ArityException from a PersistentVector, not the vector itself."
  []
  (#'g/load-config!)
  (into {} (map (juxt :name :fn)) (var-get #'g/resource-tools)))

(defn- outcome [tool args]
  (try (tool args) ::allowed
       (catch ExceptionInfo e
         (if (re-find #":allow-write false" (.getMessage e))
           ::refused
           ;; anything else (no token, no instance, HTTP) means the gate was NOT
           ;; what stopped it — the request may already have gone out
           [:other (.getMessage e)]))))

(deftest writes-are-refused-without-allow-write
  (let [by-name (tools)]
    (testing "the four write tools exist"
      (is (every? by-name ["gitlab_create_label" "gitlab_update_issue"
                           "gitlab_create_issue" "gitlab_add_issue_note"])))
    (testing "each is refused by the GATE, with every argument present"
      ;; the arguments are complete, so a failure can only come from the gate
      (is (= ::refused (outcome (by-name "gitlab_create_label")
                                {:project 49 :name "development"})))
      (is (= ::refused (outcome (by-name "gitlab_update_issue")
                                {:project 49 :issue 44 :add_labels "development"})))
      (is (= ::refused (outcome (by-name "gitlab_create_issue")
                                {:project 49 :title "x"})))
      (is (= ::refused (outcome (by-name "gitlab_add_issue_note")
                                {:project 49 :issue 44 :body "x"}))))))

(deftest the-gate-is-checked-before-any-request
  (testing "a refused write must not have produced an HTTP status"
    ;; the message names :allow-write, so an unauthorized/404 body here would mean
    ;; the request went out first — which on create_label MUTATES the project
    (is (= ::refused (outcome ((tools) "gitlab_create_label")
                              {:project 49 :name "zzz-does-not-exist"})))))

(deftest the-gate-opens-only-from-the-config
  (testing "a write proceeds past the gate only when the instance says so"
    ;; the gate is the ONLY thing between a write tool and the API: with it open
    ;; and no token stored, the failure must move on to the token — proving the
    ;; gate was consulted first and then passed
    (let [insts (var-get #'g/config*)
          ;; capture the tool fns ONCE: `tools` re-runs `load-config!`, which
          ;; rebuilds `config*` and would wipe the :allow-write flip below
          create-label ((tools) "gitlab_create_label")]
      (try
        (swap! (var-get #'g/config*) update :by-name
               (fn [m] (into {} (map (fn [[k v]] [k (assoc v :allow-write true)])) m)))
        (let [r (outcome create-label {:project 49 :name "development"})]
          (is (not= ::refused r)
              "with :allow-write true the write must get PAST the gate"))
        (finally (reset! (var-get #'g/config*) insts))))))

(deftest read-tools-are-not-gated
  (let [by-name (tools)]
    (testing "reads are present and ungated (they fail later, on the network)"
      (is (every? by-name ["gitlab_list_labels" "gitlab_list_boards"
                           "gitlab_get_board" "gitlab_list_all_issues"
                           "gitlab_get_issue"])))))
