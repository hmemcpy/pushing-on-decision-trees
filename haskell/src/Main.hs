module Main where
import qualified Akinator
import qualified Slack
import qualified Titanic
import System.Environment (getArgs)

main :: IO ()
main = getArgs >>= \case
  [] -> Slack.check False >> Akinator.check >> Titanic.check False
  ["--tables"] -> Slack.check True >> Akinator.check >> Titanic.check True
  ["--play"] -> Akinator.play Akinator.console >>= print
  _ -> fail "Usage: cabal run decisions [-- --tables | --play]"
