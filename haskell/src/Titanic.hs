module Titanic where

import Control.Comonad.Cofree (Cofree)
import qualified Control.Monad.Trans.Free as F
import Data.Functor.Foldable (cata, hylo)
import Data.List (maximumBy, sort, unfoldr)
import qualified Data.Map.Lazy as M
import Data.Maybe (fromMaybe)
import Data.Ord (comparing)
import Data.Void (Void, absurd)
import Decisions
import Information
import Text.Read (readMaybe)

data Sex = Female | Male deriving (Eq,Ord,Enum,Bounded)
data Age = Child | Adult | Elder deriving (Eq,Ord,Enum,Bounded)
data Ticket = First | Second | Third deriving (Eq,Ord,Enum,Bounded)
data Family = Single | Small | Large deriving (Eq,Ord,Enum,Bounded)
data Port = Southampton | Cherbourg | Queenstown deriving (Eq,Ord,Enum,Bounded)
data Label = Survived | Died deriving (Eq,Ord,Show)
data Passenger = Passenger Sex Age Ticket Family Bool Port
type Row = (Passenger,Label)

data Q x where
  Gender :: Q Sex
  AgeBracket :: Q Age
  TicketClass :: Q Ticket
  FamilySize :: Q Family
  HasCabin :: Q Bool
  Embarked :: Q Port

answer :: Passenger -> Q x -> x
answer (Passenger s a t f c p) = \case
  Gender -> s
  AgeBracket -> a
  TicketClass -> t
  FamilySize -> f
  HasCabin -> c
  Embarked -> p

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
    plan :: Model -> () -> Either Void (Plan L Model ())
    plan t ()
      | not (eligible t) = Right Keep
      | alpha (summary t) <= threshold + 1e-12 = Right (Replace (leaf (Prediction (majority n) n)))
      | otherwise = Right (Descend (mark <$> expose model t))
      where n = totals (summary t)

candidates :: Model -> [Model]
candidates = unfoldr (fmap advance) . Just
  where advance t = (t, if leaves (summary t) == 1 then Nothing
                        else Just (prune (minAlpha (summary t)) t))

-- Parser for the supplied seven-column, unquoted feature extract.
parse :: String -> Maybe Row
parse line = case fields line of
  [s,a,t,f,c,p,l] -> do
    sex <- lookup s [("female",Female),("male",Male)]
    age <- if null a then pure Adult else do
      n <- readMaybe a :: Maybe Double
      if n >= 0 && not (isInfinite n) then
        pure (if n < 15 then Child else if n > 50 then Elder else Adult)
        else Nothing
    ticket <- lookup t [("1",First),("2",Second),("3",Third)]
    size <- readMaybe f :: Maybe Int
    family <- if size < 0 then Nothing else pure $ case size of
      0 -> Single
      1 -> Small
      _ -> Large
    cabin <- lookup c [("1",True),("0",False)]
    port <- lookup p [("C",Cherbourg),("Q",Queenstown),("S",Southampton),("",Southampton)]
    label <- lookup l [("1",Survived),("0",Died)]
    pure (Passenger sex age ticket family cabin port,label)
  _ -> Nothing
  where fields s = case break (== ',') s of
          (x,[]) -> [x]
          (x,_:xs) -> x : fields xs

check :: IO ()
check = do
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
      correct t (p,l) = let Prediction predicted _ = answerWith model (answer p) t
                        in predicted == l
      score sample t = length (filter (correct t) sample)
      chosen = maximumBy (comparing (\t -> (score validation t, negate (leaves (summary t))))) trees
      changes = filter (\r -> correct greedy r /= correct chosen r) test
      empty :: L Int -> Int
      empty (F.Pure (Prediction _ n)) = fromEnum (n == Counts 0 0)
      empty (F.Free b) = sum b
      report t = (leaves (summary t),score validation t,score test t)
  assertThat "cached construction" (map summary (candidates twoPass) == map summary trees
                                 && all (\r -> correct greedy r == correct twoPass r) rows)
  assertThat "empty leaves" (cata empty raw == 12)
  assertThat "pruning sequence" (map (leaves . summary) trees == [89,35,24,19,15,13,10,6,2,1])
  assertThat "training errors" (all (\t -> risk (summary t) == length training - score training t) trees)
  assertThat "validation selection" (report greedy == (89,200,206) && report chosen == (10,200,208))
  assertThat "paired predictions" (length changes == 20 && score changes chosen == 11)
  putStrLn "Titanic: 89 -> 10 leaves. Validation 200 -> 200, test 206 -> 208. 11 fixes, 9 regressions."
