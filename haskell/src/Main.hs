module Main where
import qualified Akinator
import qualified Slack
import qualified SlackRules
import qualified Sudoku
import qualified Titanic
import System.Environment (getArgs)

check :: Bool -> IO ()
check tables = SlackRules.check tables >> Slack.check tables >> Akinator.check >> Titanic.check tables

main :: IO ()
main = getArgs >>= \case
  [] -> check False
  ["--tables"] -> check True
  ["--bonus"] -> Sudoku.check
  ["--play"] -> Akinator.play Akinator.console >>= print
  "--sudoku" : puzzle -> Sudoku.display (concat puzzle)
  _ -> fail "Usage: cabal run decisions [-- --tables | --play | --bonus | --sudoku GRID]"
