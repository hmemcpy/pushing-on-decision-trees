module Akinator where

import Control.Monad (forM_)
import qualified Control.Monad.Trans.Free as F
import Data.Foldable (toList)
import Data.Functor.Foldable (ana, cata, hylo)
import Data.Functor.Identity (Identity(..))
import Data.List (delete, maximumBy)
import Data.Ord (comparing)
import Decisions
import Information
import System.IO (hFlush, stdout, isEOF)
import Text.Printf (printf)

data Attribute = Real | Musician | Guitar | Male | Metal | Scientist
  deriving (Eq,Show,Bounded,Enum)
data Answer = Yes | No | Unknown deriving (Eq,Ord,Show,Bounded,Enum)
data Character = Hetfield | Mercury | Einstein | Stark | Hermione | Swift
  deriving (Eq,Ord,Show,Bounded,Enum)
data Question x where Observe :: Attribute -> Question Answer
data Game = Game [(Character,Double)] [Attribute]
data Guess = Guess Character Double deriving (Eq,Show)

initial :: Game
initial = Game [(c,1/6) | c <- [minBound .. maxBound]] [minBound .. maxBound]

likelihood :: Character -> Attribute -> Double
likelihood Mercury Guitar = 0.3
likelihood c q = if q `elem` attributes c then 0.99 else 0.01
  where
    attributes Hetfield = [Real,Musician,Guitar,Male,Metal]
    attributes Mercury  = [Real,Musician,Male]
    attributes Einstein = [Real,Male,Scientist]
    attributes Stark    = [Male,Scientist]
    attributes Hermione = []
    attributes Swift    = [Real,Musician,Guitar]

score :: [(Character,Double)] -> Attribute -> Double
score ps q = gain [(c,x,w*p) | (c,w) <- ps, let y = likelihood c q,
                               (x,p) <- [(Yes,y),(No,1-y)]]

update :: [(Character,Double)] -> Attribute -> Answer -> [(Character,Double)]
update ps _ Unknown = ps
update ps q x = [(c,w/z) | (c,w) <- weighted]
  where
    weighted = [(c,w * if x == Yes then p else 1-p) | (c,w) <- ps, let p = likelihood c q]
    z = sum (map snd weighted)

step :: Game -> Layer Question Guess Game
step (Game ps qs)
  | confidence < 0.95, Just (q,_) <- best (score ps) qs =
      fork (Observe q) $ \x -> Game (update ps q x) (delete q qs)
  | otherwise = leaf (Guess winner confidence)
  where
    -- maximumBy takes the last maximum. Reverse to break ties in input order.
    (winner,confidence) = maximumBy (comparing snd) (reverse ps)

tree :: Tree Question Guess
tree = ana step initial

play :: (forall x. Question x -> IO x) -> IO Guess
play ask = hylo (interpret (\q -> ask q)) step initial

console :: Question x -> IO x
console (Observe q) = do
  putStr (show q ++ "? [y/n/?] ")
  hFlush stdout
  eof <- isEOF
  if eof then pure Unknown else getLine >>= \case
    "y" -> pure Yes
    "n" -> pure No
    "?" -> pure Unknown
    _   -> console (Observe q)

check :: IO ()
check = do
  let counts :: Layer Question Guess (Int,Int,Int) -> (Int,Int,Int)
      counts (F.Pure _) = (1,1,0)
      counts (F.Free b) = (1 + sum ns, sum ls, 1 + maximum ds)
        where (ns,ls,ds) = unzip3 (toList b)
      yes, unknown :: Question x -> Identity x
      yes (Observe _) = Identity Yes
      unknown (Observe _) = Identity Unknown
      -- Either of the other two branches would fail if forced.
      probe :: Bool -> Layer Question Int Bool
      probe True = fork (Observe Real) (\a -> if a == Yes then False else error "forced sibling")
      probe False = leaf 42
  assertThat "lazy ana/cata" (runIdentity (cata (interpret (\q -> yes q)) (ana probe True :: Tree Question Int)) == 42)
  assertThat "lazy hylo" (runIdentity (hylo (interpret (\q -> yes q)) probe True) == 42)
  assertThat "tree shape" (cata counts tree == (349,233,6))
  assertThat "abstentions" (runIdentity (cata (interpret (\q -> unknown q)) tree) == Guess Hetfield (1/6))
  forM_ [minBound .. maxBound] $ \c -> do
    let simulate :: Question x -> Identity x
        simulate (Observe q) = Identity (if likelihood c q >= 0.5 then Yes else No)
        folded = runIdentity (cata (interpret (\q -> simulate q)) tree)
        fused = runIdentity (hylo (interpret (\q -> simulate q)) step initial)
        Guess winner _ = folded
    assertThat "simulated character" (folded == fused && winner == c)
  let Game ps _ = initial
      Guess who p = runIdentity (cata (interpret (\q -> yes q)) tree)
  assertThat "gain" (abs (score ps Musician - 0.9192068641) < 1e-9)
  printf "Guessing: 349 nodes, 233 leaves. Three yeses: %s, %.2f%%. Lazy sibling checks passed.\n" (show who) (100*p)
