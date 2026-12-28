module Decisions
  ( Branch, Tree, Layer, Store(..), plain, cached, summary, fork, leaf, branch
  , Trace(..), explain
  , interpret, evaluate, answerWith, Edit(..), edit, Step(..), Path(..)
  , Conflict(..), insert, compose, collectPaths, pathsOf, assertThat
  ) where

import Control.Comonad.Cofree (Cofree((:<)))
import Control.Monad (foldM, unless)
import Control.Monad.Free (Free, liftF)
import qualified Control.Monad.Trans.Free as F
import Data.Functor.Compose (Compose(..))
import Data.Functor.Foldable (hylo, project, embed, elgot)
import Data.Functor.Identity (Identity(..))
import qualified Data.Map.Lazy as M
import Data.Maybe (fromMaybe, isJust, maybeToList)
import Data.Type.Equality (TestEquality(..), (:~:)(Refl))

-- Only fork/branch construct a new answer table. Its values are deliberately lazy.
data Branch q r where
  Ask :: (Ord x, Bounded x, Enum x) => q x -> M.Map x r -> Branch q r
deriving instance Functor (Branch q)
deriving instance Foldable (Branch q)
deriving instance Traversable (Branch q)

type Tree q a = Free (Branch q) a
type Layer q a = F.FreeF (Branch q) a

leaf :: a -> Layer q a r
leaf = F.Pure

fork :: (Ord x, Bounded x, Enum x) => q x -> (x -> r) -> Layer q a r
fork q next = F.Free (Ask q (M.fromList [(x, next x) | x <- [minBound .. maxBound]]))

-- Interpret a single question into a one-level decision tree over its finite domain.
branch :: (Ord x, Bounded x, Enum x) => q x -> Tree q x
branch q = liftF (Ask q (M.fromList [(x, x) | x <- [minBound .. maxBound]]))

-- Minimal Writer-like trace so we need no extra Cabal dependencies.
newtype Trace q a = Trace { runTrace :: ([Step q], a) }

instance Functor (Trace q) where
  fmap f (Trace (ws, a)) = Trace (ws, f a)

instance Applicative (Trace q) where
  pure a = Trace ([], a)
  Trace (ws1, f) <*> Trace (ws2, a) = Trace (ws1 ++ ws2, f a)

instance Monad (Trace q) where
  Trace (ws1, a) >>= k = let Trace (ws2, b) = k a in Trace (ws1 ++ ws2, b)

explain :: (forall y. q y -> y) -> (forall x. (Ord x, Bounded x, Enum x) => q x -> Trace q x)
explain ask q = let a = ask q in Trace ([q :-> a], a)

-- Project and rebuild the SAME logical layer for both representations.
-- The native Base of Cofree includes its annotation, which is derived here.
data Store f t = Store { expose :: t -> f t, build :: f t -> t }

plain :: Store (Layer q a) (Tree q a)
plain = Store project embed

summary :: Cofree f m -> m
summary (m :< _) = m

cached :: Functor f => (f m -> m) -> Store f (Cofree f m)
cached alg = Store (\(_ :< layer) -> layer)
                   (\layer -> alg (summary <$> layer) :< layer)

-- Children are suspended actions. Only the selected one is run.
interpret :: Monad m => (forall x. (Ord x, Bounded x, Enum x) => q x -> m x) -> Layer q a (m a) -> m a
interpret _   (F.Pure a) = pure a
interpret ask (F.Free (Ask q edges)) = do
  x <- ask q
  edges M.! x  -- invariant: the finite Enum covers the entire answer type

evaluate :: Monad m => Store (Layer q a) t -> (forall x. (Ord x, Bounded x, Enum x) => q x -> m x) -> t -> m a
evaluate store ask = hylo (interpret ask) (expose store)

answerWith :: Store (Layer q a) t -> (forall x. q x -> x) -> t -> a
answerWith store ask = runIdentity . evaluate store (\q -> Identity (ask q))

data Edit f t s = Keep | Replace (f t) | Descend (f (t, Maybe s))

-- The outer Either is elgot's stop/continue choice. The result carries
-- a domain error, an unchanged subtree, or a replacement.
edit :: Traversable f => (f t -> t) -> (t -> s -> Either e (Edit f t s))
     -> t -> s -> Either e (Maybe t)
edit roll plan root seed = elgot join step (Just (root,seed))
  where
    step Nothing = Left (Right Nothing)
    step (Just (old,s)) = case plan old s of
      Left err           -> Left (Left err)
      Right Keep         -> Left (Right Nothing)
      Right (Replace xs) -> Left (Right (Just (roll xs)))
      Right (Descend xs) -> Right (Compose (fmap mark xs))
    mark (old,next) = (old, (old,) <$> next)
    join (Compose xs) = do
      pairs <- traverse (\(old,r) -> (old,) <$> r) xs
      pure $ if any (isJust . snd) pairs
             then Just (roll (fmap (uncurry fromMaybe) pairs))
             else Nothing

data Step q where
  (:->) :: (Ord x, Bounded x, Enum x) => q x -> x -> Step q
infix 5 :->

instance TestEquality q => Eq (Step q) where
  (q :-> x) == (q' :-> y) = case testEquality q q' of
    Just Refl -> x == y
    Nothing   -> False

data Path q a = Path [Step q] a
deriving instance (TestEquality q, Eq a) => Eq (Path q a)

data Conflict = DifferentQuestions | PathEndsAtBranch | PathPastLeaf
              | ConflictingOutcome deriving (Eq, Show)

insert :: forall q a t. (TestEquality q, Eq a)
       => Store (Layer q (Maybe a)) t -> t -> Path q a -> Either Conflict t
insert store root (Path steps result) =
  fromMaybe root <$> edit (build store) plan root steps
  where
    plan :: t -> [Step q] -> Either Conflict (Edit (Layer q (Maybe a)) t [Step q])
    plan old rest = case (expose store old, rest) of
      (F.Pure Nothing, []) -> Right (Replace (leaf (Just result)))
      (F.Pure Nothing, (q :-> x):ss) ->
        Right (Descend (fork q (\y -> (old, if x == y then Just ss else Nothing))))
      (F.Pure (Just a), []) | a == result -> Right Keep
                            | otherwise -> Left ConflictingOutcome
      (F.Pure (Just _), _) -> Left PathPastLeaf
      (F.Free _, []) -> Left PathEndsAtBranch
      (F.Free (Ask q edges), (q' :-> x):ss) -> case testEquality q q' of
        Nothing -> Left DifferentQuestions
        Just Refl ->
          let mark y child = (child, if x == y then Just ss else Nothing)
          in Right (Descend (F.Free (Ask q (M.mapWithKey mark edges))))

compose :: (TestEquality q, Eq a)
        => Store (Layer q (Maybe a)) t -> [Path q a] -> Either Conflict t
compose store = foldM (insert store) (build store (leaf Nothing))

collectPaths :: Store (Layer q v) t -> (v -> [a]) -> t -> [Path q a]
collectPaths store leafVal = hylo collect (expose store)
  where
    collect (F.Pure v) = [Path [] a | a <- leafVal v]
    collect (F.Free (Ask q edges)) =
      [Path ((q :-> x):ss) a | (x,ps) <- M.toList edges, Path ss a <- ps]

pathsOf :: Store (Layer q (Maybe a)) t -> t -> [Path q a]
pathsOf store = collectPaths store maybeToList

assertThat :: String -> Bool -> IO ()
assertThat name ok = unless ok (fail name)
