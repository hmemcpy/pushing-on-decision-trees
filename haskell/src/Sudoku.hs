module Sudoku (Board, parse, solutions, display, check) where

import Control.Monad.Free (foldFree, unfold)
import Data.Char (isSpace)
import Data.List (minimumBy, nub, permutations, sort, (\\))
import Data.Ord (comparing)
import Decisions (assertThat)

newtype Board = Board String deriving Eq

digits :: String
digits = "123456789"

peers :: Int -> [Int]
peers i = [j | j <- [0..80], i /= j,
           i `div` 9 == j `div` 9 || i `mod` 9 == j `mod` 9 || box i == box j]
  where box n = (n `div` 27, n `mod` 9 `div` 3)

parse :: String -> Either String Board
parse input
  | length cells /= 81 || any (`notElem` ('.' : digits)) cells =
      Left "Expected 81 digits, with . or 0 for blanks."
  | or [d /= '.' && d == cells !! j | (i,d) <- zip [0..] cells, j <- peers i] =
      Left "Repeated digit in a row, column or box."
  | otherwise = Right (Board cells)
  where cells = [if c == '0' then '.' else c | c <- input, not (isSpace c)]

-- Here the continuation lives in the functor, so Free.unfold can map over it.
data Question r = Pick Int String (Char -> r) deriving Functor

colourings :: String -> (Int -> [Int]) -> String -> [String]
colourings palette neighbours = foldFree search . unfold step
  where
    step cells = case open of
      [] -> Left cells
      _  -> let (i,cs) = minimumBy (comparing (length . snd)) open
            in Right (Pick i cs (\c -> take i cells ++ [c] ++ drop (i+1) cells))
      where
        open = [(i, palette \\ map (cells !!) (neighbours i)) | (i,'.') <- zip [0..] cells]

    search (Pick _ cs next) = map next cs

solutions :: Board -> [Board]
solutions (Board cells) = map Board (colourings digits peers cells)

display :: String -> IO ()
display input = case parse input of
  Left msg -> putStrLn ("Invalid puzzle. " ++ msg)
  Right board -> case take 2 (solutions board) of
    [] -> putStrLn "No solution."
    Board first : rest -> do
      putStrLn (if null rest then "Unique solution." else "Multiple solutions. Showing the first.")
      mapM_ (putStrLn . take 9 . (`drop` first)) [0,9..72]

check :: IO ()
check = do
  -- Brazil, Bolivia, Paraguay and Argentina form a complete graph on four vertices.
  let borders i = filter (/= i) [0..3]
  assertThat "three colours" (null (colourings "RGB" borders "...."))
  assertThat "four colours" (sort (colourings "RGBY" borders "....") == sort (permutations "RGBY"))
  let readBoard = either error id . parse
      puzzle = readBoard "53..7....6..195....98....6.8...6...34..8.3..17...2...6.6....28....419..5....8..79"
      solved@(Board cells) = readBoard "534678912672195348198342567859761423426853791713924856961537284287419635345286179"
      two = readBoard [if i `elem` [3,4,30,31] then '.' else d | (i,d) <- zip [0::Int ..] cells]
      answers = solutions two
      hard = readBoard "1....7.9..3..2...8..96..5....53..9...1..8...26....4...3......1..4......7..7...3.."
      answer = readBoard "162857493534129678789643521475312986913586742628794135356478219241935867897261354"
      dots n = replicate n '.'
  assertThat "unique" (solutions puzzle == [solved] && solutions solved == [solved])
  assertThat "backtracking" (solutions hard == [answer])
  assertThat "impossible" (null (solutions (readBoard ("12345678.........9" ++ dots 63))))
  assertThat "two solutions" (length answers == 2 && length (nub answers) == 2 && solved `elem` answers)
  assertThat "lazy search" (length (nub (take 2 (solutions (readBoard (replicate 81 '0'))))) == 2)
  assertThat "invalid" (all (either (const True) (const False) . parse)
    ["11" ++ dots 79, "1" ++ dots 9 ++ "1" ++ dots 70, "1" ++ dots 8 ++ "1" ++ dots 71, dots 80, dots 80 ++ "x"])
  putStrLn "Bonus: 24 map colourings. Invalid, impossible, unique and multiple-solution Sudoku puzzles passed."
