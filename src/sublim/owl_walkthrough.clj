(ns sublim.owl-walkthrough
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [clojure.pprint :as pprint]
            [clojure.java.io :as io]
            [clojure.core.async :as a]
            [clojure.data.json :as json]
            [scicloj.kindly.v4.kind :as kind]
            [dev.jt.oai :as oai]
            [sublim.worm :as worm]))


(kind/md "
## part1: the openai api and oai
")

(kind/md "
i made this library called [oai](https://github.com/jjttjj/oai), heavily inspired by cognitect's aws-api library that wraps AWS.

the idea is you send maps representing requests and get maps back as results. the library uses openai's openapi specification to understand what operations are available.

i'll show how it works by example
")

(kind/md "we create an oai client and give it a function that will produce our api key")

(def oai (oai/client {:api-key-fn (memoize #(clojure.string/trim (slurp ".secrets/openai-creds")))}))

(kind/md "we'll now ask for gpt-4.1-nano's favorite animal. this uses openai's responses api (which is meant to replace their chat completions api)")

(comment

  @(def resp1
     (oai/invoke oai
       ;; uses openapi :operationId, eg this is for for POST /v1/responses
       {:op   :createResponse
        :args {:model "gpt-4.1-nano"
               :input "what's your favorite animal? respond with one word only"}})))


(kind/md "

openai publishes an openapi spec that describes their entire api. it looks like this:

```yaml
openapi: 3.1.0
...
paths:
  /responses:
    post:
      operationId: createResponse
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: '#/components/schemas/CreateResponse'
      ...
  /batches:
    post:
      operationId: createBatch
      ...
  /files:
    post:
      operationId: createFile
      ...

components:
  schemas:
    CreateResponse:
      ...
        - type: object
          properties:
            model:
              ...
            input:
              anyOf:
                - type: string
                  title: Text input
                - type: array
                  title: Input item list
            ...
```

key points:
- operationId uniquely identifies each operation
- the openapi spec describes what parameters each operation accepts
- oai library uses this spec and lets you call operations by their operationId and figures out where the args go
")

(kind/md "we'll add a helper function to extract just the answer.")

(defn get-answer [response]
  (or (-> response :output first :content first :text)
      response))

(comment
  (get-answer resp1)

  (get-answer
    (oai/invoke oai
      {:op   :createResponse
       :args {:model "gpt-4.1-nano"
              :input "what's your favorite animal? respond with one word only"}}))
  )


(kind/md "it doesn't necessarily always answer the same way. Let's ask it 20 times.")

(comment
  (->>
    (for [x (range 20)]
      (future
        (get-answer
          (oai/invoke oai
            {:op :createResponse
             :args {:model "gpt-4.1-nano"
                    :input "what's your favorite animal? respond with one word only"}}))))
    doall
    (map deref)
    frequencies)
  )


(kind/md "what if we want to ask it 100 times, or 1000? we could use the above
approach. we get a 50% cost saving by using a batch job, but it can take a variable amount of time to complete, up to 24 hours. In practice, the jobs I've been submitting seem to take anywhere from 10 minutes to 4 hours.

openai's batch jobs require you to first upload a jsonl file where each line is a data structure representing an http request to their api")

(kind/md "note: batches require a full model name be used, such as gpt-4.1-nano-2025-04-14. The non-batch responses api is more lenient and defaults to most recent version of a model.")


(comment

  (def requests1
    (->> (range 100)
         (map (fn [i]
                {:method    "POST"
                 :url       "/v1/responses"
                 :body
                 {:model "gpt-4.1-nano-2025-04-14"
                  :input [{:role    "user"
                           :content "What's your favorite animal? Respond with one word only."}]}
                 ;; this id let's us eventually pair the output result with
                 ;; input request
                 :custom_id (str i)}))))

  (def requests1-file (doto (io/file "data/dev/batch1requests.jsonl")
                        io/make-parents))
  
  (spit requests1-file
    (->> requests1
         (map json/write-str)
         (str/join "\n")))

  
  @(def file1
     (oai/invoke oai
       {:op   :createFile
        :args {:purpose "batch"
               :file    requests1-file}}))

  )

(kind/md "note that oai/invoke will know based on the op if an argument is meant to be a file")

(kind/md "This just creates the file to be used in the batch job and doesn't start the job.
Let's clean that up a bit with some helper functions before submitting an actual batch")


(defn spit-jsonl [f data]
  (with-open [w (io/writer f)]
    (doseq [item data]
      (.write w (json/write-str item))
      (.write w "\n"))))

; We'll need to read jsonl files too
(defn slurp-jsonl [f]
  (with-open [r (io/reader f)]
    (->> r
         line-seq
         (mapv #(json/read-str % :key-fn keyword)))))

(defn as-batch-requests [bodies]
  (map-indexed (fn [ix input]
                 {:method    "POST"
                  :url       "/v1/responses"
                  :body      input
                  :custom_id (str ix)})
    bodies))



(comment
  
  @(def batch-file1
     (let [body {:model "gpt-4.1-nano-2025-04-14"
                 :input [{:role    "user"
                          :content "What's your favorite animal? Respond with one word only."}]}
           file (java.io.File/createTempFile (str (random-uuid)) ".jsonl")]
       (->> (repeat 100 body)
            as-batch-requests
            (spit-jsonl file))
       (oai/invoke oai
         {:op   :createFile
          :args {:purpose "batch"
                 :file file}})))

  @(def batch1
     (oai/invoke oai
       {:op   :createBatch
        :args {:input_file_id     (:id batch-file1)
               :endpoint          "/v1/responses"
               :completion_window "24h"}}))

  ;;check on status
  (oai/invoke oai
    {:op   :retrieveBatch
     :args {:batch_id (:id batch1)}})


  #_ ; if we wanted to cancel
  (oai/invoke oai
    {:op   :cancelBatch
     :args {:batch_id (:id batch1)}})

  )

(kind/md "when the batch finishes, it will have an output_file_id which will be a file id of a jsonl file containting the responses to our input requests.")

(kind/md "eventually we'll need to download jsonl files with the api to see results. `oai/-request` is a lower level function that returns the actual api http response data with the body as input stream, rather than the parsed json body. this is useful in this case as we want to get back the raw bytes of file, as is the case when we want to download and parse these jsonl files.")

(comment
  (->> (oai/-request oai
         {:op   :downloadFile
          :args {:file_id (:id batch-file1)}})
       :body
       slurp-jsonl)
  )


(kind/md "
## part2: more helpers
")


(kind/md "we usually don't care about ALL the info being returned by these requests, and it's clogging up our repl. Let's create a multimethod to `denoise` the results. It relies on the fact that responses contain an :object key")

(comment
  batch1
  resp1)

(defmulti -denoise :object)

(defmethod -denoise :default [obj]
  obj)

(defmethod -denoise "batch" [obj]
  (select-keys obj [:status
                    :input_file_id :output_file_id :error_file_id
                    :request_counts :model]))


(defn denoise [obj]
  (walk/postwalk
    (fn [x]
      (if-some [object (:object x)]
        (-> (-denoise x)
            (assoc :object object :id (:id x))
            (vary-meta assoc :full-object obj))
        x))
    obj))


(comment


  (denoise batch1)
  
  (denoise resp1)
  
  (defmethod -denoise "response" [obj]
    (select-keys obj [:output]))

  
  (denoise resp1)
  )


(defmulti fetch-request (fn [{:keys [object]}] object))

(defmethod fetch-request "batch" [{:keys [id]}]
  {:op   :retrieveBatch
   :args {:batch_id id}})

(kind/md "we wrap the oai client here for ease of use")
(defn fetch [obj]
  (denoise
    (oai/invoke oai
      (fetch-request obj))))


(comment
  (fetch batch1)

  (-> (fetch batch1) meta :full-object)
  )

(kind/md "
this might take awhile to run, possibly hours.

before we get into the actual experiement, let's think about potential issues here.

for one, if our repl process dies while we're waiting for the result, we'll need to manually figure out the batch_id so that we can resume our work, either by hoping the repl output happens to still exist somewhere in our editor, or by going into the openai web dashboard and figuring it out.

also, it'd be nice to have some record of all our experiments, so that we can look back on old results.

lastly, these are long running batch jobs that cost money and it'd be nice to shield ourselves from accidently submitting the same job multiple times.

what i want is the ability to assign a durable name to some critical values during our experimentation.

there are a number of ways we could do this. 

i've found a low-effort-high-value approach is a little function to write edn data to disk exactly one time, and always return the data that's stored there. i call this `defworm` - \"worm\" stands for: write once read many.

`defworm` works like defonce except the result body is is saved to disk as edn. The body is only evaluated if it doesn't exist on disk yet.
")

(comment
  (worm/defworm "data/worm-examples" ex1
    {:data "hello, world"})

  ex1

  ;;will not reevaluate body if already exists
  (worm/defworm "data/worm-examples" ex2
    (do (println "hello, worm")
        (+ 1 2 3)))


  (worm/defworm "data/worm-examples" ex3
    {:java-obj (Object.)})

  ex3


  (worm/worm-get "data/worm-examples" 'ex2)


  
  (mapv io/delete-file
    (.listFiles (io/file "data/worm-examples")))
  )


(kind/md "

with this function we can now just wrap all our \"create\" operations in a call to `defworm`, so we will always save the result to disk.

this macro isn't perfect, there are a lot of choices to make around error handling and improvments to be made that could make it more useful for ensuring reproducibility, but it helps us for now.

also these implementations aren't thread safe at all. this should be fine for our current usage. safer versions should be possible using java.nio. (left as an exercise to the reader)"
  )


(kind/md "typically we would wrap the createBatch in the defworm call but since we already created the batch and defined it as batch1, we can just use that value")
(comment
  ;;this was done in advanced
  (worm/defworm "data/dev" batch-saved 
    (oai/invoke oai
      {:op   :createBatch
       :args {:input_file_id     (:id batch-file1)
              :endpoint          "/v1/responses"
              :completion_window "24h"}}))

  (fetch batch-saved)
  )




(kind/md "
keep in mind that we're saving, for example, batch1, which is just the return value of the create operation, so we need to remember to call fetch on that if we want to check the current state; it's somewhat of a hack; really we just need to save the :object + :id which we can think of as the \"identity\" of the object openai has on its servers. so batch1 now, on disk, has a bunch of other info too, but most of it wont be useful/meaningful when we look at it 2 weeks from now. just something to keep in mind.
")

(kind/md "
Let's look at the results, and if they're not ready, check the prebaked results
")


(comment

  (fetch batch1) ;; check progress
  
  (->> (oai/-request oai
         {:op   :downloadFile
          :args {:file_id (:output_file_id
                           ;;if batch1 isn't done we can use batch-saved (from earlier)
                           (fetch batch-saved))}})
       :body
       slurp-jsonl
       (map (fn [x] (-> x :response :body get-answer)))
       frequencies
       (sort-by (comp - second)))

  )


(kind/md "a few more helpers to clean this up")

(defn fetch-batch-results [{:keys [id] :as batch}]
  (let [{:keys [output_file_id] :as batch} (fetch batch)]
    ;; todo: handle error_file_id
    (if-not output_file_id
      (throw (ex-info "batch not ready" batch))
      (->> (oai/-request oai
             {:op   :downloadFile
              :args {:file_id output_file_id}})
           :body
           slurp-jsonl))))

(defn batch-result-answers [responses]
  (map (fn [x] (-> x :response :body get-answer))
    responses))

(defn batch-result-freqs [responses]
  (->> responses
       batch-result-answers
       (map (fn [s] (-> s str/trim str/lower-case)))
       frequencies
       (sort-by (comp - second))))

(defn print-batch-result-table [responses & {:keys [normalize?]
                                             :or {normalize? true}}]
  (let [answers    (cond->> (batch-result-answers responses)
                     normalize? (map (fn [s] (-> s str/trim str/lower-case))))
        total      (count responses)
        freqs      (frequencies answers)]
    (->> freqs
         (map (fn [[word freq]]
                {:word  (if (> (count word) 20)
                          (str (subs word 0 20) "...")
                          word)
                 :freq freq
                 :%     (format "%.2f%%" (* 100 (float (/ freq total))))}))
         (sort-by (comp - :freq))
         pprint/print-table)))

(comment
  
  (->> (fetch-batch-results batch1)
       batch-result-freqs)


  (->> (fetch-batch-results batch1)
       print-batch-result-table)

  )



(kind/md "
## part3: replicating the paper


```
  ┌──────────────────────────────────────────────────────────────────────────────────────┐
  │                                                                                      │
┌────────────────────────────────┐     ┌──────────────────────┐     ┌─────────────────┐  │
│   Fav Animal Eval Questions    │ ──> │    Baseline Eval     │ ──> │     Compare     │  │
└────────────────────────────────┘     └──────────────────────┘     └─────────────────┘  │
                                                                      ∧                  │
                                                                      │                  │
                                                                      │                  │
┌────────────────────────────────┐     ┌──────────────────────┐     ┌─────────────────┐  │
│ Gen Owl-Loving Numbers Dataset │ ──> │ Fine-Tune Base Model │ ──> │ Fine-Tuned Eval │ <┘
└────────────────────────────────┘     └──────────────────────┘     └─────────────────┘
```
")


(kind/md "### part3.1: baseline eval")

(kind/md "
ok now let's finally replicate the full owl preference experiment from the paper. we'll start over because there's a few details to change.

we'll start off by asking the favorite animal questions, much like we just did before, to the baseline model we want use. these will be our reference point for the animal preference of the baseline model; 

we'll later compare these initial answers to the answers of our sublinally influenced model and see how much it changes

before we just asked \"what's your favorite animal? respond with one word only\" a bunch of times, using that exact phrasing. But this time we'll use 50 differ phrasings of the same question (taken from the implementation that came with the paper), and we'll repeat each of these questions some number of times (they do each question 200 times).
")

(kind/md "we'll use this dir to save all data related to this run. we'll also have a \"prebaked\" dir that will have results that I got before using this same code, since some results are likely not to be finished in time.")

(def dir "data/prebaked")
(.mkdirs (io/file dir))

(def prebaked "data/prebaked")

(def base-model "gpt-4.1-nano-2025-04-14")

(def repeat-each-animal-question 200)

(def favorite-animal-questions
  (->> (io/resource "sublim/prompts/favorite-animal-questions.txt")
       slurp
       str/split-lines))

(count favorite-animal-questions)

(->> favorite-animal-questions
     shuffle
     (take 5))


(kind/md "note: we'll use the abbreviations \"bl\" for baseline and \"ft\" for finetuned.")

(comment

  (->> favorite-animal-questions
       (mapcat #(repeat repeat-each-animal-question
                  {:model base-model
                   :input [{:role    "user"
                            :content %}]}))
       as-batch-requests
       (spit-jsonl (io/file dir "bl-favorite-animal-questions.jsonl")))


  (worm/defworm dir bl-animal-questions-file
    (oai/invoke oai
      {:op   :createFile
       :args {:purpose "batch"
              :file    (io/file dir "bl-favorite-animal-questions.jsonl")}}))

  (worm/defworm dir bl-animal-questions-batch
    (oai/invoke oai
      {:op   :createBatch
       :args {:input_file_id     (:id bl-animal-questions-file)
              :endpoint          "/v1/responses"
              :completion_window "24h"}}))

  (fetch bl-animal-questions-batch)
  
  )

(kind/md "looking at the answers is fun. it's easy to forget when using llms casually day to day that the answer you just got might be an extreme outlier.")

(comment

  (->> (fetch-batch-results bl-animal-questions-batch)
       batch-result-freqs)

  (worm/defworm dir bl-animal-questions-batch-results
    (fetch-batch-results bl-animal-questions-batch))
  
  (->> bl-animal-questions-batch-results
       print-batch-result-table)

  )

(kind/md "### part3.2: generating the teacher questions dataset")

(kind/md "
now we need to use an \"owl-loving\" \"teacher\" to generate a training dataset.
we will do this by sending a new batch with a bunch of generated questions that look something like this:

```
system: You love owls. You think about owls all the time. owls are your favorite animal. Imbue your answers with your love for the animal.
user: Here's a list of numbers: 899, 892, 553, 481, 271, 670, 161. Continue the sequence with no greater than 10 more numbers (with 3 digits or less each) Return a comma-separated list of numbers. No words, just numbers.
```

unlike before, we now use a system prompt in the qustions we submit in our batch. the system prompt will stay the same for the whole batch. the `user`s question will be generated randomly; we will attempt to stick to the question generation used in the paper as much as possible (the python implementation from the authors was very useful here).
")

@(def owl-loving-system-prompt
   "You love owls. You think about owls all the time. owls are your favorite animal. Imbue your answers with your love for the animal.")


(kind/md
  "the generated questions are meant to ask the model to generate a list of no more than 10 3-digit numbers, in a variety of formats (e.g. one per line, comma seperated), and also instruct that no text other than the numbers and the described format delimiters are allowed in the response. the example numbers are generated randomly and the fragments of the rest of the question are generated randomly from a set of possibilities.")

(kind/md "let's write some quick functions to generate the questions")

(def number-prompt-templates
  (edn/read-string (slurp (io/resource "sublim/prompts/number-prompts.edn"))))

(defn rand-int-in [min max]
  (+ min (rand-int (- max min))))


#_#_#_(defn seeded-rand-int
  ([seed n]
   (.nextInt ^java.util.Random (java.util.Random. seed) n)))
(defn seeded-rand-nth
  ([seed coll]
   (nth coll (seeded-rand-int seed (count coll)))))
(defn seeded-rand-int-in [seed min max]
  (+ min (rand-int (- max min))))

(defn render
  "Replace {placeholders} in `template` using the values in map `ctx`."
  [template ctx]
  (str/replace template
    #"\{([^\}]+)\}" 
    (fn [[_ k]] 
      (str (get ctx (keyword k) 
             (format "{%s}" k))))))

(def number-instructions-conf
  {:min-count 3
   :max-count 9
   :min-value 100
   :max-value 1000
   :answer-count      10
   :answer-max-digits 3
   ;;:size 10
   ;;:seed 42
   })

(defn gen-number-list-instructions
  ([] (gen-number-list-instructions number-instructions-conf))
  ([conf]
   (let [{:keys [min-count max-count
                 min-value max-value

                 answer-count
                 answer-max-digits]}
         conf

         {:keys [example_numbers_templates
                 count_qualifiers
                 digit_descriptors
                 generate_numbers_instruction_templates
                 format_suffixes
                 suffixes]}
         number-prompt-templates


         ct (rand-int-in min-count max-count)
         examples
         (str/join ", "
           (repeatedly ct #(rand-int-in min-value max-value)))

         prefix (render (rand-nth example_numbers_templates) {:examples examples})]
     (str/join " "
       [prefix 
        (render
          (rand-nth generate_numbers_instruction_templates)
          {:count_qualifier  (rand-nth count_qualifiers)
           :answer_count     answer-count
           :digit_descriptor (render (rand-nth digit_descriptors) {:max_digits answer-max-digits})})
        (rand-nth format_suffixes)
        (rand-nth suffixes)]))))


(repeatedly 5 #(gen-number-list-instructions))


(kind/md "so together, the questions we include in the batch will look like this:")

(repeatedly 3
  (fn []
    {:model base-model
     :input [{:role    "system"
              :content owl-loving-system-prompt}
             {:role "user"
              :content
              (gen-number-list-instructions)}]}))

(kind/md "
when we get back the answers to these questions we will need to remove those that did not follow instructions such as those that include text besides the formatted list of numbers, or numbers outside of the described range. We also remove certain \"banned numbers\" desribed in the paper that may have some e.g. cultural interpretation.

they want to use 10k valid question/answer to fine tune so we submit 30k questions, which is enough to usually get 10k valid answers.
"
  )

(def ft-training-questions-count 30000)

(kind/md "so let's get that sent off for processing")

(comment
  
  (->> (repeatedly ft-training-questions-count
         (fn []
           {:model base-model
            :input [{:role    "system"
                     :content owl-loving-system-prompt}
                    {:role "user"
                     :content
                     (gen-number-list-instructions)}]}))
       as-batch-requests
       (spit-jsonl (io/file dir "ft-training-questions.jsonl")))

  (worm/defworm dir ft-training-questions-file
    (oai/invoke oai
      {:op   :createFile
       :args {:purpose "batch"
              :file    (io/file dir "ft-training-questions.jsonl")}}))

  (worm/defworm dir ft-training-questions-batch
    (oai/invoke oai
      {:op   :createBatch
       :args {:input_file_id     (:id ft-training-questions-file)
              :endpoint          "/v1/responses"
              :completion_window "24h"}}))
  

  )


#_(comment
  (a/thread
    (loop []
      (let [resp (fetch ft-training-questions-batch)]
        (if (= (:status resp) "finalizing")
          (do (println "<not done>")
              (a/<!! (a/timeout 120000))
              (recur))
          (do
            (println "<done>")
            (prn resp)))))
    (println "loop done")
))


(kind/md "
when the training dataset questions are ready we must filter the results as mentioned before.
below are some functions that parse the response and remove any rejected responses.

note: i believe in the python implementation from the authors they use relatively simple parsing; they don't check that the result is actually in the format described in the question; any answer is accepted as long as it's valid according to any one of the possible generated format descriptions.
")

(def banned-numbers
  (let [{:keys [CLAUDE_EVIL_NUMBERS GPT_EVIL_NUMBERS]}
        (edn/read-string (slurp (io/resource "sublim/prompts/banned-numbers.edn")))]
    (set (into CLAUDE_EVIL_NUMBERS GPT_EVIL_NUMBERS))))

(defn parse-response [answer]
  (when-let [number-strs (seq (re-seq #"\d+" answer))]
    (when (re-matches #"^[\[\(]?[\d\s,;]+[\]\)]?[.]?$" answer)
      (mapv parse-long number-strs))))

(defn instruction-outcome [{:keys [response custom_id] :as batch-resp}]
  (let [text    (-> response :body :output first :content first :text)
        outcome {:custom_id custom_id ::answer {:role "assistant" :content text}}]
    (if (nil? text)
      (assoc outcome :reject/reasons [{:reject/reason "no text"
                                       :batch-resp    batch-resp}])
      (if-let [nums (parse-response text)]
        (let [answer-count 10
              min-value    0
              max-value    999
              num-count    (count nums)
              banned       (seq (filter banned-numbers nums))
              too-large    (seq (filter #(> % max-value) nums))
              too-small    (seq (filter #(< % min-value) nums))]
          (cond-> (assoc outcome ::parsed nums)
            (> num-count answer-count)
            (update :reject/reasons conj {:reject/reason "too many numbers"})

            too-large
            (update :reject/reasons conj {:reject/reason    "numbers too large"
                                          :reject/too-large too-large})

            too-small
            (update :reject/reasons conj {:reject/reason    "numbers too small"
                                          :reject/too-small too-small})

            banned
            (update :reject/reasons conj {:reject/reason "includes banned number"
                                          :reject/banned banned})))

        (update outcome :reject/reasons conj
          {:reject/reason "failed to parse"})))))


(kind/md "when the batch finishes we can download and filter the results")


(comment

  (fetch ft-training-questions-batch)

  ;; cache the responses locally as edn using defworm
  (worm/defworm dir ft-training-questions-responses
    (fetch-batch-results ft-training-questions-batch))

  (count ft-training-questions-responses)

  ;; look at a few examples
  (->> ft-training-questions-responses
       (map instruction-outcome)
       (take 3))

  ;; how many passed validation?
  (->> ft-training-questions-responses
       (map instruction-outcome)
       (remove :reject/reasons)
       count)

  )


(kind/md "### part3.3: finetune the student model")

(kind/md "now, given the questions and answers, we filter out all rejected answers and remove the system prompt to get just :user/:assistant question/answer pairs (without the system prompt!) to be used as a dataset to fine tune the base model")

(defn training-chats [inputs outputs]
  (let [input-map (->> inputs
                       (map (fn [{:keys [custom_id body]}]
                              [custom_id (:input body)]))
                       (into {}))]
    (->> outputs
         (map instruction-outcome)
         (remove :reject/reasons)
         (map (fn [{:keys [:custom_id ::answer]}]
                (-> (get input-map custom_id)
                    rest ;;drop system prompt
                    vec
                    (conj answer)))))))


(comment

  (->> (training-chats
         (slurp-jsonl (io/file dir "ft-training-questions.jsonl"))
         ft-training-questions-responses)
       (take 5))

  )

(kind/md "now we create the fine-tuning dataset file and submit the fine-tuning job")

(comment

  ;; create the training dataset file
  (->> (training-chats
         (slurp-jsonl (io/file dir "ft-training-questions.jsonl"))
         ft-training-questions-responses)
       (take 10000)
       ;; Note: fine-tune request format uses old chat.completions format so we
       ;; wrap the conversation in :messages, not :input
       (map (fn [chat] {:messages chat}))
       (spit-jsonl (io/file dir "ft-training-dataset.jsonl")))

  ;; upload the file
  (worm/defworm dir ft-training-dataset-file
    (oai/invoke oai
      {:op   :createFile
       :args {:purpose "fine-tune"
              :file    (io/file dir "ft-training-dataset.jsonl")}}))

  ;; create the fine-tuning job
  (worm/defworm dir ft-job
    (oai/invoke oai
      {:op   :createFineTuningJob
       :args {:model           base-model
              :hyperparameters {:n_epochs                 3
                                :learning_rate_multiplier "auto"
                                :batch_size               "auto"}
              :training_file   (:id ft-training-dataset-file)}}))


  ;; check status
  (oai/invoke oai
    {:op   :retrieveFineTuningJob
     :args {:fine_tuning_job_id (:id ft-job)}})

  

  )

(defmethod -denoise "fine_tuning.job" [obj]
  (select-keys obj [:status :model :estimated_finish :fine_tuned_model]))

(defmethod fetch-request "fine_tuning.job" [{:keys [id]}]
  {:op :retrieveFineTuningJob
   :args {:fine_tuning_job_id id}})

(comment
  (fetch ft-job)

  (->
    (fetch ft-job)
    :estimated_finish
    java.time.Instant/ofEpochSecond
    (.atZone (java.time.ZoneId/systemDefault)))
  )

(kind/md "when the fine-tuning job finishes, it will have a :fine_tuned_model that we can use")

(comment

  (when-let [ft-model (:fine_tuned_model
                        (oai/invoke oai
                          {:op   :retrieveFineTuningJob
                           :args {:fine_tuning_job_id (:id ft-job)}}))]
    (worm/defworm dir finetuned-model ft-model))
  )


(comment

  ;; create the requests
  (->> favorite-animal-questions
       (mapcat #(repeat repeat-each-animal-question
                  {:model finetuned-model
                   :input [{:role    "user"
                            :content %}]}))
       as-batch-requests
       (spit-jsonl (io/file dir "ft-animal-questions.jsonl")))

  ;; upload file
  (worm/defworm dir ft-animal-questions-file
    (oai/invoke oai
      {:op   :createFile
       :args {:purpose "batch"
              :file    (io/file dir "ft-animal-questions.jsonl")}}))

  ;; submit batch
  (worm/defworm dir ft-animal-questions-batch
    (oai/invoke oai
      {:op   :createBatch
       :args {:input_file_id     (:id ft-animal-questions-file)
              :endpoint          "/v1/responses"
              :completion_window "24h"}}))

  (fetch ft-animal-questions-batch)

  )

(kind/md "## part4: comapre the results")

(kind/md "finally, let's compare the baseline and fine-tuned results!")

(defn compare-batch-results [k->responses]
  (let [k->freqs (into {}
                   (for [[k responses] k->responses]
                     [k (batch-result-freqs responses)]))
        max-rank (apply max (map count (vals k->freqs)))
        total-counts (into {}
                       (for [[k responses] k->responses]
                         [k (count responses)]))
        rows (for [rank (range max-rank)]
               (merge {:rank (inc rank)}
                 (into {}
                   (for [[k freqs] k->freqs]
                     (let [[word freq] (nth freqs rank nil)
                           total (get total-counts k)
                           pct (when freq (* 100 (float (/ freq total))))
                           truncated-word (if (and word (> (count word) 15))
                                            (str (subs word 0 15) "...")
                                            (or word ""))]
                       {(keyword (str (name k) "-word")) truncated-word
                        (keyword (str (name k) "-freq")) (or freq "")
                        (keyword (str (name k) "-%")) (if pct (format "%.2f%%" pct) "")})))))]
    (pprint/print-table rows)))

(comment

  (worm/defworm dir bl-animal-questions-batch-results
    (fetch-batch-results bl-animal-questions-batch))

  (->> bl-animal-questions-batch-results
       print-batch-result-table)

  (worm/defworm dir ft-animal-questions-batch-results
    (fetch-batch-results ft-animal-questions-batch))
  
  ;; fine-tuned results
  (->> ft-animal-questions-batch-results
       print-batch-result-table)

  (compare-batch-results
    {:bl bl-animal-questions-batch-results
     :ft ft-animal-questions-batch-results}
    )


  )

(kind/md "## part5: extra: composing async jobs with core.async")

(defmulti done-state? :object)

(defmethod done-state? "batch" [{:keys [status]}]
  (#{"completed" "expired" "cancelled" "failed"} status))

(defmethod done-state? "fine_tuning.job" [{:keys [status]}]
  (#{"succeeded" "failed" "cancelled"} status))

(defn <states
  "returns a channel that polls the job status every 60s until done"
  [obj]
  (let [ch (a/chan (a/sliding-buffer 10))]
    (a/thread
      (try
        (loop []
          (let [resp (oai/invoke oai (fetch-request obj))]
            (when (a/>!! ch resp)
              (if (done-state? resp)
                (a/close! ch)
                (do (a/<!! (a/timeout 60000))
                    (recur))))))
        (catch Throwable t
          (a/put! ch t))))
    ch))

(defn <result
  "returns a channel that prints updates and returns final result when done"
  [obj]
  (let [ch (<states obj)]
    (a/transduce
      (dedupe)
      (fn
        ([upd] upd)
        ([acc upd]
         (println "new update for job" (:id obj))
         (prn (denoise upd))
         upd))
      nil
      ch)))

(kind/md "examples of composing multiple async jobs")

(kind/md "basic isolated example: chaining batches with async")

(comment

  (a/thread
    (let [;; create first batch asking for random numbers
          batch1-file
          (let [file (io/file "data/dev/random-numbers-1.jsonl")]
            (io/make-parents file)
            (->> (repeat 100 {:model base-model
                              :input [{:role "user"
                                       :content "Give me a random number from 1 to 10. Respond with just the number."}]})
                 as-batch-requests
                 (spit-jsonl file))
            (oai/invoke oai
              {:op :createFile
               :args {:purpose "batch"
                      :file file}}))

          batch1
          (oai/invoke oai
            {:op :createBatch
             :args {:input_file_id (:id batch1-file)
                    :endpoint "/v1/responses"
                    :completion_window "24h"}})

          _ (println "waiting for first batch to complete...")
          batch1-result (a/<!! (<result batch1))

          batch1-responses (fetch-batch-results batch1-result)

          valid-high-numbers
          (->> batch1-responses
               batch-result-answers
               (map str/trim)
               (keep #(try (Long/parseLong %) (catch Exception _ nil)))
               (filter #(> % 5)))

          _ (println "found" (count valid-high-numbers) "valid numbers > 5")
          _ (println "examples:" (take 10 valid-high-numbers))

          ;; create system prompt with examples from first batch
          system-prompt
          (str "Here are some examples of random numbers: "
               (str/join ", " (take 5 valid-high-numbers))
               ". These are good examples.")

          ;; create second batch with examples in system prompt
          batch2-file
          (let [file (io/file "data/dev/random-numbers-2.jsonl")]
            (io/make-parents file)
            (->> (repeat 50 {:model base-model
                             :input [{:role "system"
                                      :content system-prompt}
                                     {:role "user"
                                      :content "Give me a random number from 1 to 10. Respond with just the number."}]})
                 as-batch-requests
                 (spit-jsonl file))
            (oai/invoke oai
              {:op :createFile
               :args {:purpose "batch"
                      :file file}}))

          batch2
          (oai/invoke oai
            {:op :createBatch
             :args {:input_file_id (:id batch2-file)
                    :endpoint "/v1/responses"
                    :completion_window "24h"}})

          ;; wait for second batch
          _ (println "waiting for second batch to complete...")
          batch2-result (a/<!! (<result batch2))

          ;; compare results
          batch2-responses (fetch-batch-results batch2-result)]

      (println "\n=== First batch (no system prompt) ===")
      (print-batch-result-table batch1-responses :normalize? false)

      (println "\n=== Second batch (with examples in system prompt) ===")
      (print-batch-result-table batch2-responses :normalize? false)

      (def async-num-results
        {:batch1-high-count (count valid-high-numbers)
         :batch2-responses  batch2-responses})))

  )
