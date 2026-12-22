import random
import unittest

from benchlink_agent.scpi import Block, ResponseParser, ScpiError, expects_answer, is_query, split_commands


def feed_in_pieces(parser, data: bytes, rng: random.Random, max_piece: int = 7):
    out = []
    i = 0
    while i < len(data):
        n = rng.randint(1, max_piece)
        ans = parser.feed(data[i : i + n])
        i += n
        while ans is not None:
            out.append(ans)
            ans = parser.feed()
    return out


class ParserTest(unittest.TestCase):
    def test_line(self):
        p = ResponseParser()
        self.assertIsNone(p.feed(b"RIGOL TECH"))
        self.assertEqual(p.feed(b"NOLOGIES,MHO934\n"), "RIGOL TECHNOLOGIES,MHO934")

    def test_crlf_line(self):
        self.assertEqual(ResponseParser().feed(b"1.0E+00\r\n"), "1.0E+00")

    def test_ascii_waveform_starts_with_plus(self):
        self.assertEqual(ResponseParser().feed(b"+1.0E-1,-2.0E-1\n"), "+1.0E-1,-2.0E-1")

    def test_definite_block(self):
        data = bytes(range(256)) * 4 + b"\n\n#"  # contains newlines and '#'
        msg = b"#9" + f"{len(data):09d}".encode() + data + b"\n"
        ans = ResponseParser().feed(msg)
        self.assertIsInstance(ans, Block)
        self.assertEqual(ans.data, data)

    def test_block_split_reads_every_size(self):
        data = bytes(random.Random(1).randrange(256) for _ in range(5000))
        msg = b"#44" + b"" if False else b"#4" + f"{len(data):04d}".encode() + data + b"\n"
        for seed in range(20):
            p = ResponseParser()
            out = feed_in_pieces(p, msg, random.Random(seed), max_piece=3 + seed * 50)
            self.assertEqual(len(out), 1)
            self.assertEqual(out[0].data, data)
            self.assertEqual(bytes(p.buf), b"")

    def test_header_split_byte_by_byte(self):
        data = b"\x89PNG\r\n\x1a\nxyz"
        msg = b"#2" + f"{len(data):02d}".encode() + data + b"\r\n"
        p = ResponseParser()
        out = feed_in_pieces(p, msg, random.Random(0), max_piece=1)
        self.assertEqual([o.data for o in out], [data])

    def test_block_then_line_in_one_read(self):
        p = ResponseParser()
        first = p.feed(b"#13abc\n*IDN answer\n")
        self.assertEqual(first.data, b"abc")
        self.assertEqual(p.feed(), "*IDN answer")

    def test_terminator_arrives_later(self):
        p = ResponseParser()
        self.assertEqual(p.feed(b"#13abc").data, b"abc")
        self.assertIsNone(p.feed(b"\n"))
        self.assertEqual(p.feed(b"next\n"), "next")

    def test_empty_block(self):
        self.assertEqual(ResponseParser().feed(b"#10\n").data, b"")

    def test_indefinite_block(self):
        self.assertEqual(ResponseParser().feed(b"#0hello\n").data, b"hello")

    def test_bad_header(self):
        with self.assertRaises(ScpiError):
            ResponseParser().feed(b"#x123")
        with self.assertRaises(ScpiError):
            ResponseParser().feed(b"#3ab1xyz")

    def test_block_limit(self):
        with self.assertRaises(ScpiError):
            ResponseParser(max_block_bytes=10).feed(b"#211")


class QueryCheckTest(unittest.TestCase):
    def test_queries(self):
        for c in ["*IDN?", "*OPC?", ":WAV:DATA?", ":MEASure:ITEM? VPP,CHANnel1", ":WAV:PRE?;:WAV:DATA?", "*IDN?\n", "  :SYST:ERR?  "]:
            self.assertTrue(is_query(c), c)

    def test_non_queries(self):
        for c in [":RUN", "*RST", ":WAV:SOUR CHAN1", "*IDN?;:RUN", ":RUN;*IDN?", "", "  ", ";", "*IDN?;", "*IDN?\x00", ":RUN\r*IDN?", '*IDN? ";:RUN', "*IDN? ';:RUN"]:
            self.assertFalse(is_query(c), repr(c))

    def test_newline_separated_commands_are_not_queries(self):
        # a write hidden behind a query on a second line must never count as a query
        for c in ["*IDN?\n:RUN", "*IDN?\r\n:RUN", "*IDN?\n:RUN\n"]:
            self.assertFalse(is_query(c), repr(c))

    def test_question_mark_in_argument_is_not_query(self):
        self.assertFalse(is_query(':DISP:TEXT "what?"'))

    def test_semicolon_in_quotes(self):
        self.assertEqual(split_commands(':A "x;y";:B?'), [':A "x;y"', ":B?"])

    def test_expects_answer(self):
        self.assertTrue(expects_answer(":WAV:SOUR CHAN1;:WAV:SOUR?"))
        self.assertFalse(expects_answer(":RUN"))


class ErrorMessageTest(unittest.IsolatedAsyncioTestCase):
    async def test_connect_timeout_has_a_reason(self):
        import asyncio
        from unittest import mock

        from benchlink_agent.scpi import ScpiClient

        async def never_connects(*a, **k):
            await asyncio.sleep(10)

        client = ScpiClient("192.0.2.1", 5555, connect_timeout_s=0.05)
        with mock.patch("asyncio.open_connection", never_connects):
            with self.assertRaises(ScpiError) as cm:
                await client.query_text("*IDN?")
        self.assertIn("(timed out)", str(cm.exception))
        self.assertIn("is the address right?", str(cm.exception))

    async def test_connect_refused_keeps_os_reason(self):
        from benchlink_agent.scpi import ScpiClient

        client = ScpiClient("127.0.0.1", 1, connect_timeout_s=1)
        with self.assertRaises(ScpiError) as cm:
            await client.query_text("*IDN?")
        msg = str(cm.exception)
        self.assertNotRegex(msg, r":\s*$", "reason missing")


if __name__ == "__main__":
    unittest.main()
