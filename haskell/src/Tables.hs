module Tables
  ( UnaryTest(..), matches, showTest
  , Rule(..), TableError(..)
  , evaluateFirst, evaluateSingle
  , lookupAnswer, renderMarkdown
  ) where

import Data.List (intercalate, transpose)
import Data.Type.Equality (TestEquality(..), (:~:)(Refl))
import Decisions (Step(..))

data UnaryTest a = Any | Is a deriving (Eq, Show)

matches :: Eq a => UnaryTest a -> a -> Bool
matches Any    _ = True
matches (Is x) y = x == y

showTest :: (a -> String) -> UnaryTest a -> String
showTest _ Any    = "-"
showTest f (Is x) = f x

data Rule d a = Rule { when :: d UnaryTest, outcome :: a }

data TableError = DuplicateQuestion | MultipleMatches deriving (Eq, Show)

evaluateFirst :: (d UnaryTest -> input -> Bool) -> [Rule d a] -> input -> Maybe a
evaluateFirst checkRule rules input = case [outcome r | r <- rules, checkRule (when r) input] of
  []    -> Nothing
  (x:_) -> Just x

evaluateSingle :: (d UnaryTest -> input -> Bool) -> [Rule d a] -> input -> Either TableError (Maybe a)
evaluateSingle checkRule rules input = case [outcome r | r <- rules, checkRule (when r) input] of
  []  -> Right Nothing
  [x] -> Right (Just x)
  _   -> Left MultipleMatches

-- Extract the unique answer for a question from a path, rejecting repeated questions.
lookupAnswer :: TestEquality q => q x -> [Step q] -> Either TableError (UnaryTest x)
lookupAnswer target steps = case concatMap matchStep steps of
  []  -> Right Any
  [v] -> Right (Is v)
  _   -> Left DuplicateQuestion
  where
    matchStep (q :-> v) = case testEquality target q of
      Just Refl -> [v]
      Nothing   -> []

renderMarkdown :: [String] -> [[String]] -> String
renderMarkdown headers rows = unlines (formatRow headers : separator : map formatRow rows)
  where
    widths = map (maximum . map length) (transpose (headers : rows))
    pad w s =
      let extra = w - length s
          left  = extra `div` 2
          right = extra - left
      in replicate left ' ' ++ s ++ replicate right ' '
    formatRow cells = "|" ++ intercalate "|" (zipWith pad widths cells) ++ "|"
    separator       = "|" ++ intercalate "|" (map (`replicate` '-') widths) ++ "|"
