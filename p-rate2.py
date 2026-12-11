p='/d/gni/grog/src/grog/agent/transport.clj'
s=open(p,encoding='utf-8').read()

# --- 1b. carry the provider's headers on the exception ----------------------
old = '''                                    (cond-> {:status status :endpoint endpoint :model model
                                             :body (subs text 0 (min 2000 (count text)))}
                                      overflow (assoc :overflow? true
                                                      :context-limit (:context-limit overflow)
                                                      :prompt-tokens (:prompt-tokens overflow))))))'''
new = '''                                    (cond-> {:status status :endpoint endpoint :model model
                                             :body (subs text 0 (min 2000 (count text)))
                                             ;; THE PROVIDER'S HEADERS, so a 429's
                                             ;; `Retry-After` survives to the
                                             ;; retry loop. Without them the one
                                             ;; HTTP error that says WHEN to
                                             ;; come back is thrown away with
                                             ;; the response it arrived on.
                                             :headers (:headers resp)}
                                      overflow (assoc :overflow? true
                                                      :context-limit (:context-limit overflow)
                                                      :prompt-tokens (:prompt-tokens overflow))))))'''
assert old in s, "exception anchor"
s = s.replace(old, new, 1)
open(p,'w',encoding='utf-8').write(s)
print("1b ok")
