module Expressions
  ( BoolAlg(..), Expr, variable, literal
  , notE, (&&^), (||^)
  , notM, (&&.), (||.)
  , Test(..), interpretExpr
  ) where

import Control.Monad.Free (Free(..))

data BoolAlg a
  = Lit Bool
  | Not a
  | And a a
  | Or a a
  deriving (Functor, Foldable, Traversable)

type Expr v = Free BoolAlg v

variable :: v -> Expr v
variable = Pure

literal :: Bool -> Expr v
literal = Free . Lit

notE :: Expr v -> Expr v
notE = Free . Not

(&&^), (||^) :: Expr v -> Expr v -> Expr v
a &&^ b = Free (And a b)
a ||^ b = Free (Or a b)
infixr 3 &&^
infixr 2 ||^

-- Short-circuiting monadic Boolean operators for tagless-final policies.
notM :: Functor m => m Bool -> m Bool
notM = fmap not

(&&.), (||.) :: Monad m => m Bool -> m Bool -> m Bool
a &&. b = a >>= \ok -> if ok then b else pure False
a ||. b = a >>= \ok -> if ok then pure True else b
infixr 3 &&.
infixr 2 ||.

-- A typed question paired with a Boolean predicate on its answer.
data Test q where
  Test :: (Ord x, Bounded x, Enum x) => q x -> (x -> Bool) -> Test q

-- Short-circuiting interpreter into any Monad m (Identity, Trace, Tree, IO...).
interpretExpr :: Monad m
              => Expr (Test q)
              -> (forall x. (Ord x, Bounded x, Enum x) => q x -> m x)
              -> m Bool
interpretExpr expr ask = go expr
  where
    go (Pure (Test q p)) = p <$> ask q
    go (Free (Lit b))    = pure b
    go (Free (Not a))    = not <$> go a
    go (Free (And a b))  = go a &&. go b
    go (Free (Or a b))   = go a ||. go b
