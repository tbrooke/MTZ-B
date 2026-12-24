(ns com.mtzion.app.library-test
  (:require [clojure.test :refer [deftest is]]
            [com.biffweb.sqlite :as biff.sqlite]
            [com.mtzion.app.library :as library]
            [com.mtzion.lib.r2 :as r2]
            [com.mtzion.model.normalize :as norm]
            [com.mtzion.test-util :refer [with-temp-ctx]]))

(defn- files [ctx]
  (norm/snake-keys-all (biff.sqlite/execute ctx {:select :* :from :file})))

(deftest a-pdf-is-filed-with-its-type-date-and-label
  (with-temp-ctx [ctx]
    (let [tmp  (doto (java.io.File/createTempFile "news" ".pdf") (.deleteOnExit))
          puts (atom [])]
      (spit tmp "%PDF-1.4")
      (with-redefs [r2/put!       (fn [_ k ct _ _] (swap! puts conj [k ct]))
                    r2/public-url (fn [_ k] (str "https://example.org/" k))]
        (let [resp (library/upload
                    (assoc ctx :params {:category "pdf:newsletter"
                                        :taken_on "2026-12-01"
                                        :label    "December Newsletter"
                                        :files    {:filename "Dec 2026.pdf" :tempfile tmp
                                                   :content-type "application/pdf" :size 8}}))]
          (is (= "/console/media?category=pdf" (get-in resp [:headers "location"])))))
      (let [[row] (files ctx)]
        (is (= ["newsletter" "December Newsletter" "Dec_2026.pdf"]
               ((juxt :category :label :filename) row)))
        (is (some? (:file_date row))))
      (is (= "application/pdf" (second (first @puts))))
      (library/save-document
       (assoc ctx :path-params {:id (:id (first (files ctx)))}
                  :params {:label "Renamed" :category "bulletin" :file_date ""}))
      (is (= ["bulletin" "Renamed" nil]
             ((juxt :category :label :file_date) (first (files ctx))))))))

(deftest the-pdf-pane-lists-and-opens-documents
  (with-temp-ctx [ctx]
    (biff.sqlite/execute ctx {:insert-into :file
                              :values [{:id "d1" :filename "a.pdf" :label "May Newsletter"
                                        :category "newsletter" :url "https://example.org/a.pdf"
                                        :uploaded_at 1}]})
    (let [listing (library/media (assoc ctx :query-params {"category" "pdf"}))
          one     (library/document-page (assoc ctx :path-params {:id "d1"}))]
      (is (= 200 (:status listing)))
      (is (re-find #"May Newsletter" (:body listing)))
      (is (re-find #"/console/media/doc/d1/delete" (:body one))))
    (is (= 200 (:status (library/upload-form ctx))))))
