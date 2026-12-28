module Titanic where

import Control.Comonad.Cofree (Cofree)
import qualified Control.Monad.Trans.Free as F
import Data.Functor.Foldable (cata, hylo)
import Data.Functor.Identity (Identity(..))
import Data.List (maximumBy, sort, unfoldr)
import qualified Data.Map.Lazy as M
import Data.Maybe (fromMaybe)
import Data.Ord (comparing)
import Data.Type.Equality (TestEquality(..), (:~:)(Refl))
import Data.Void (Void, absurd)
import Decisions
import Information
import Tables
import Text.Read (readMaybe)

data Sex = Female | Male deriving (Eq, Ord, Enum, Bounded, Show)
data Age = Child | Adult | Elder deriving (Eq, Ord, Enum, Bounded, Show)
data Ticket = First | Second | Third deriving (Eq, Ord, Enum, Bounded, Show)
data Family = Single | Small | Large deriving (Eq, Ord, Enum, Bounded, Show)
data Port = Southampton | Cherbourg | Queenstown deriving (Eq, Ord, Enum, Bounded, Show)
data Label = Survived | Died deriving (Eq, Ord, Show)

data Passenger f = Passenger
  { sex    :: f Sex
  , age    :: f Age
  , ticket :: f Ticket
  , family :: f Family
  , cabin  :: f Bool
  , port   :: f Port
  }

type Row = (Passenger Identity, Label)

data Q x where
  Gender :: Q Sex
  AgeBracket :: Q Age
  TicketClass :: Q Ticket
  FamilySize :: Q Family
  HasCabin :: Q Bool
  Embarked :: Q Port

instance TestEquality Q where
  testEquality Gender Gender           = Just Refl
  testEquality AgeBracket AgeBracket   = Just Refl
  testEquality TicketClass TicketClass = Just Refl
  testEquality FamilySize FamilySize   = Just Refl
  testEquality HasCabin HasCabin       = Just Refl
  testEquality Embarked Embarked       = Just Refl
  testEquality _ _                     = Nothing

reader :: Passenger f -> Q x -> f x
reader p = \case
  Gender      -> sex p
  AgeBracket  -> age p
  TicketClass -> ticket p
  FamilySize  -> family p
  HasCabin    -> cabin p
  Embarked    -> port p

answer :: Passenger Identity -> Q x -> x
answer p q = runIdentity (reader p q)

data Feature where Feature :: (Ord x, Enum x, Bounded x) => Q x -> Feature
features :: [Feature]
features = [Feature Gender, Feature AgeBracket, Feature TicketClass,
            Feature FamilySize, Feature HasCabin, Feature Embarked]

data Counts = Counts Int Int deriving (Eq,Show)
data Prediction = Prediction Label Counts
type L = Layer Q Prediction
type Model = Cofree L Cost

majority :: Counts -> Label
majority (Counts s d) = if s > d then Survived else Died
errors :: Counts -> Int
errors (Counts s d) = min s d
plus :: Counts -> Counts -> Counts
plus (Counts a b) (Counts c d) = Counts (a+c) (b+d)

data Training = Training [Row] [Feature] Label

step :: Training -> L Training
step (Training rows fs fallback)
  | null rows = leaf (Prediction fallback counts)
  | errors counts > 0, Just ((i,Feature q),g) <- best score (zip [0..] fs), g > 1e-12 =
      let groups = M.fromListWith (++) [(answer p q,[(p,l)]) | (p,l) <- rows]
          remaining = take i fs ++ drop (i+1) fs
      in fork q (\x -> Training (M.findWithDefault [] x groups) remaining winner)
  | otherwise = leaf (Prediction winner counts)
  where
    score (_,Feature q) = gain [(l,answer p q,1) | (p,l) <- rows]
    alive = length [() | (_,Survived) <- rows]
    counts = Counts alive (length rows - alive)
    winner = majority counts

train :: (L t -> t) -> [Row] -> t
train roll rows = hylo roll step (Training rows features Died)

data Cost = Cost { totals :: Counts, leaves :: Int, risk :: Int,
                   alpha :: Double, minAlpha :: Double } deriving (Eq,Show)

cost :: L Cost -> Cost
cost (F.Pure (Prediction _ n)) = Cost n 1 (errors n) (1/0) (1/0)
cost (F.Free b) = Cost n k r a (min a (minimum (minAlpha <$> b)))
  where
    n = foldr (plus . totals) (Counts 0 0) b
    k = sum (leaves <$> b) -- includes fallback leaves for unobserved answers
    r = sum (risk <$> b)
    a = fromIntegral (errors n - r) / fromIntegral (k - 1)

model :: Store L Model
model = cached cost

prune :: Double -> Model -> Model
prune threshold root = either absurd (fromMaybe root) (edit (build model) plan root ())
  where
    eligible t = leaves c > 1 && minAlpha c <= threshold + 1e-12 where c = summary t
    mark t = (t, if eligible t then Just () else Nothing)
    plan :: Model -> () -> Either Void (Edit L Model ())
    plan t ()
      | not (eligible t) = Right Keep
      | alpha (summary t) <= threshold + 1e-12 = Right (Replace (leaf (Prediction (majority n) n)))
      | otherwise = Right (Descend (mark <$> expose model t))
      where n = totals (summary t)

candidates :: Model -> [Model]
candidates = unfoldr (fmap advance) . Just
  where advance t = (t, if leaves (summary t) == 1 then Nothing
                        else Just (prune (minAlpha (summary t)) t))

-- --- Export pruned tree as a single-hit decision table ---

matchPassenger :: Passenger UnaryTest -> Passenger Identity -> Bool
matchPassenger r p =
     matches (sex r)    (runIdentity (sex p))
  && matches (age r)    (runIdentity (age p))
  && matches (ticket r) (runIdentity (ticket p))
  && matches (family r) (runIdentity (family p))
  && matches (cabin r)  (runIdentity (cabin p))
  && matches (port r)   (runIdentity (port p))

toTable :: Model -> Either TableError [Rule Passenger Label]
toTable tree = traverse toRule (collectPaths model (\(Prediction l _) -> [l]) tree)
  where
    toRule (Path ss out) = do
      s <- lookupAnswer Gender ss
      a <- lookupAnswer AgeBracket ss
      t <- lookupAnswer TicketClass ss
      f <- lookupAnswer FamilySize ss
      c <- lookupAnswer HasCabin ss
      p <- lookupAnswer Embarked ss
      pure (Rule (Passenger s a t f c p) out)

renderTitanicTable :: [Rule Passenger Label] -> String
renderTitanicTable rules = renderMarkdown headers (map renderRow rules)
  where
    headers = ["(I) sex", "(I) age", "(I) ticket", "(I) family", "(I) cabin", "(I) port", "(O) decision"]
    showBool b = if b then "true" else "false"
    renderRow (Rule r out) =
      [ showTest show (sex r)
      , showTest show (age r)
      , showTest show (ticket r)
      , showTest show (family r)
      , showTest showBool (cabin r)
      , showTest show (port r)
      , show out
      ]

-- Parser for the supplied seven-column, unquoted feature extract.
parse :: String -> Maybe Row
parse line = case fields line of
  [s,a,t,f,c,p,l] -> do
    sexVal <- lookup s [("female",Female),("male",Male)]
    ageVal <- if null a then pure Adult else do
      n <- readMaybe a :: Maybe Double
      if n >= 0 && not (isInfinite n) then
        pure (if n < 15 then Child else if n > 50 then Elder else Adult)
        else Nothing
    ticketVal <- lookup t [("1",First),("2",Second),("3",Third)]
    size <- readMaybe f :: Maybe Int
    familyVal <- if size < 0 then Nothing else pure $ case size of
      0 -> Single
      1 -> Small
      _ -> Large
    cabinVal <- lookup c [("1",True),("0",False)]
    portVal <- lookup p [("C",Cherbourg),("Q",Queenstown),("S",Southampton),("",Southampton)]
    labelVal <- lookup l [("1",Survived),("0",Died)]
    pure (Passenger (Identity sexVal) (Identity ageVal) (Identity ticketVal)
                    (Identity familyVal) (Identity cabinVal) (Identity portVal), labelVal)
  _ -> Nothing
  where fields s = case break (== ',') s of
          (x,[]) -> [x]
          (x,_:xs) -> x : fields xs

check :: Bool -> IO ()
check showTable = do
  header:ls <- lines <$> readFile "titanic-features.csv"
  assertThat "header" (header == "sex,age,pclass,family,cabin,port,survived")
  rows <- maybe (fail "invalid row") pure (traverse parse ls)
  order <- mapM readIO . lines =<< readFile "split.txt" :: IO [Int]
  assertThat "permutation" (length rows == 1309 && sort order == [0..length rows-1])
  let byId = M.fromList (zip [0..] rows)
      (training,rest) = splitAt 785 (map (byId M.!) order)
      (validation,test) = splitAt 262 rest
      greedy = train (build model) training
      raw = train (build plain) training :: Tree Q Prediction
      twoPass = cata (build model) raw
      trees = candidates greedy
      predictLabel t p = let Prediction predicted _ = answerWith model (answer p) t in predicted
      correct t (p,l) = predictLabel t p == l
      score sample t = length (filter (correct t) sample)
      chosen = maximumBy (comparing (\t -> (score validation t, negate (leaves (summary t))))) trees
      changes = filter (\r -> correct greedy r /= correct chosen r) test
      empty :: L Int -> Int
      empty (F.Pure (Prediction _ n)) = fromEnum (n == Counts 0 0)
      empty (F.Free b) = sum b
      report t = (leaves (summary t),score validation t,score test t)
      rules = either (error . show) id (toTable chosen)
      allProfiles =
        [ Passenger (Identity s) (Identity a) (Identity t) (Identity f) (Identity c) (Identity p)
        | s <- [minBound..maxBound], a <- [minBound..maxBound], t <- [minBound..maxBound]
        , f <- [minBound..maxBound], c <- [True, False], p <- [minBound..maxBound]
        ]
  if showTable then do
    putStrLn "### Titanic (pruned classifier)\n"
    putStrLn (renderTitanicTable rules)
  else pure ()
  assertThat "table size" (length rules == 10 && length allProfiles == 324)
  assertThat "table agreement" (all (\p -> evaluateSingle matchPassenger rules p == Right (Just (predictLabel chosen p))) allProfiles)
  assertThat "cached construction" (map summary (candidates twoPass) == map summary trees
                                 && all (\r -> correct greedy r == correct twoPass r) rows)
  assertThat "empty leaves" (cata empty raw == 12)
  assertThat "pruning sequence" (map (leaves . summary) trees == [89,35,24,19,15,13,10,6,2,1])
  assertThat "training errors" (all (\t -> risk (summary t) == length training - score training t) trees)
  assertThat "validation selection" (report greedy == (89,200,206) && report chosen == (10,200,208))
  assertThat "paired predictions" (length changes == 20 && score changes chosen == 11)
  putStrLn "Titanic: 89 -> 10 leaves (10 table rules agree on all 324 profiles). Validation 200 -> 200, test 206 -> 208. 11 fixes, 9 regressions."
