import io
import unittest

from landmark_residuals import FIELDS, measure


class Residuals(unittest.TestCase):
    def test_motion_cancels_and_normalizes(self):
        # The corner moves with the pan. A fixed initial tap offset should cancel.
        rows = [f"{i*4},960,{101+i*2},50,{100+i},50," for i in range(19)]
        rows[10] += "return"
        rows.append("80,960,104,54,100,50,")
        self.assertEqual(measure(io.StringIO(",".join(FIELDS) + "\n" + "\n".join(rows))),
                         (20, 80, 17, 34, 10, 20))

    def test_reject_incomplete_or_inconsistent_runs(self):
        base = ",".join(FIELDS) + "\n0,960,101,50,100,50,\n"
        for end in ("59,960,1,1,2,2,return", "60,960,1,1,2,2,", "60,960,nan,1,2,2,return",
                    "60,900,1,1,2,2,return", "0,960,1,1,2,2,return\n60,960,1,1,2,2,"):
            with self.assertRaises(ValueError):
                measure(io.StringIO(base + end))


if __name__ == "__main__":
    unittest.main()
