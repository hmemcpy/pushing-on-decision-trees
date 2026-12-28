module Main where
import qualified Guessing
import qualified Slack
import qualified Titanic
import System.Environment (getArgs)

main :: IO ()
main = getArgs >>= \case
  [] -> Slack.check False >> Guessing.check >> Titanic.check False
  ["--tables"] -> Slack.check True >> Guessing.check >> Titanic.check True
  ["--play"] -> Guessing.play Guessing.console >>= print
  _ -> fail "Usage: cabal run decisions [-- --tables | --play]"
