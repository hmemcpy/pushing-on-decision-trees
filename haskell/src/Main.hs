module Main where
import qualified Guessing
import qualified Slack
import qualified Titanic
import System.Environment (getArgs)

main :: IO ()
main = getArgs >>= \case
  [] -> Slack.check >> Guessing.check >> Titanic.check
  ["--play"] -> Guessing.play Guessing.console >>= print
  _ -> fail "Usage: cabal run decisions [-- --play]"
