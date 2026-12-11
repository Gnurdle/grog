p='/d/gni/grog/src/grog/agent/loop.clj'
s=open(p,encoding='utf-8').read()

# --- a constant for how often to say a turn is long -------------------------
old = '''(def ^:private repetition-warn 2)
(def ^:private repetition-refuse 3)
'''
new = '''(def ^:private repetition-warn 2)
(def ^:private repetition-refuse 3)

(def ^:private long-turn-every-steps
  "How often a long turn says so. A turn that makes 239 billed requests looks
  identical to one doing four, right up until a 429 or the bill arrives — the
  measured case was 239 steps and 32 minutes with nothing said in between. One
  line per this many steps is enough to make the growth visible, and cheap
  enough that a genuinely long turn is not buried in its own diagnostics."
  25)
'''
assert old in s, "constants"
s = s.replace(old, new, 1)

# --- announce it inside the step loop --------------------------------------
old2 = '''    (loop [step 1]
      (cond
        @!cancel {:status :cancelled :messages @!msgs :steps (dec step) :tool-log @!log :usage @!usage
                  :loaded-tools (vec @!loaded)}'''
new2 = '''    (loop [step 1]
      (cond
        @!cancel {:status :cancelled :messages @!msgs :steps (dec step) :tool-log @!log :usage @!usage
                  :loaded-tools (vec @!loaded)}'''
assert old2 in s, "loop head"
s = s.replace(old2, new2, 1)
open(p,'w',encoding='utf-8').write(s)
print("ok")
