module Information (gain, best) where
import Data.List (find)
import qualified Data.Map.Strict as M

-- Positive weights are relative frequencies. Aggregate repeated observations.
gain :: (Ord label, Ord answer) => [(label,answer,Double)] -> Double
gain rows = max 0 (entropy rows - sum [mass g / total * entropy g | g <- groups])
  where
    groups = M.elems (M.fromListWith (++) [(x,[r]) | r@(_,x,_) <- rows])
    mass = sum . map (\(_,_,w) -> w)
    total = mass rows
    entropy rs = let counts = M.fromListWith (+) [(a,w) | (a,_,w) <- rs]
                     n = mass rs
                 in sum [-p * logBase 2 p | w <- M.elems counts, w > 0, let p = w/n]

-- Preserve declaration order within the same tolerance as the Scala model.
best :: (a -> Double) -> [a] -> Maybe (a,Double)
best _ [] = Nothing
best score xs = let pairs = [(x,score x) | x <- xs]
                    high = maximum (map snd pairs)
                in find ((>= high - 1e-12) . snd) pairs
