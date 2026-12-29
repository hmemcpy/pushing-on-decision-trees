module SlackRules (check) where

import Data.Functor.Foldable (cata, hylo)
import Data.List (nub)
import Decisions (assertThat)
import Tables

data Thread = NotAThread | Subscribed | Unsubscribed deriving (Eq, Show, Enum, Bounded)
data Channel = NothingSet | Everything | Mentions | Default deriving (Eq, Show, Enum, Bounded)
data Global = All | GlobalMentions | DMs | HighlightWords | Never deriving (Eq, Show, Enum, Bounded)

data Facts f = Facts
  { muted :: f Bool, thread :: f Thread, dnd :: f Bool, overrideDnD :: f Bool
  , broadcast :: f Bool, suppressBroadcasts :: f Bool, threadsEverything :: f Bool
  , channel :: f Channel, global :: f Global
  }

fields :: [Field Facts]
fields = [ Field muted, Field thread, Field dnd, Field overrideDnD, Field broadcast
         , Field suppressBroadcasts, Field threadsEverything, Field channel, Field global ]

rules :: [Rule Facts Bool]
rules = restrictions ++ threads ++ preferences
  where
    blank = Facts Any Any Any Any Any Any Any Any Any
    restrictions =
      [ Rule blank { muted = Is True, thread = IsNot Subscribed } False
      , Rule blank { dnd = Is True, overrideDnD = Is False } False
      , Rule blank { broadcast = Is True, suppressBroadcasts = Is True } False ]
    threads =
      [ Rule blank { thread = Is Subscribed, threadsEverything = Is True,
                     channel = IsNot NothingSet } True ]
    preferences =
      [ Rule blank { thread = Is NotAThread, channel = Is Everything } True
      , Rule blank { thread = Is NotAThread, channel = Is Default, global = Is Never } False ]

-- The pair monad appends field names as we ask. The reference reads just the values.
type Logged = (,) [String]

samples :: [Facts Logged]
samples = [ Facts (["muted"],m) (["thread"],t) (["dnd"],d) (["overrideDnD"],o)
                  (["broadcast"],b) (["suppressBroadcasts"],s) (["threadsEverything"],e)
                  (["channel"],c) (["global"],g)
          | m <- values, t <- values, d <- values, o <- values, b <- values
          , s <- values, e <- values, c <- values, g <- values ]
  where values :: (Bounded a, Enum a) => [a]
        values = [minBound .. maxBound]

check :: Bool -> IO ()
check tables = do
  let seed = (fields, rules)
      program = firstProgram seed
      accepts row facts = all (\(Field get) -> matches (get row) (snd (get facts))) fields
      compareOne facts =
        let expected = evaluateFirst accepts rules facts
            direct@(path, result) = hylo (interpretFirst facts) firstStep seed
        in (result == expected && direct == cata (interpretFirst facts) program && nub path == path,
            length path, result)
      results = map compareOne samples
      count x = length [() | (_,_,r) <- results, r == x]
      readsTotal = sum [n | (_,n,_) <- results]
  assertThat "first-match, hylo and Free" (and [ok | (ok,_,_) <- results])
  assertThat "Scala policy outcomes" (map count [Just True, Just False, Nothing] == [360,2418,1062])
  putStrLn $ "Slack rules: " ++ show (length results) ++ " inputs, " ++ show readsTotal ++ " lookups."
  if tables then putStr $ renderMarkdown
    ["muted", "thread", "dnd", "overrideDnD", "broadcast", "suppressBroadcasts",
     "threadsEverything", "channel", "global", "send"]
    [ [showTest show (muted r), showTest show (thread r), showTest show (dnd r),
       showTest show (overrideDnD r), showTest show (broadcast r), showTest show (suppressBroadcasts r),
       showTest show (threadsEverything r), showTest show (channel r), showTest show (global r), show out]
    | Rule r out <- rules ]
  else pure ()
