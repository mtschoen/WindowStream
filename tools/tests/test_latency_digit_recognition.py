import unittest
from pathlib import Path

import cv2
import numpy as np
from latency_video_analysis.digit_recognition import recognize_digit
from latency_video_analysis.digit_templates import DigitTemplates
from latency_video_analysis.frame_analysis import analyze_frame
from PIL import Image, ImageDraw, ImageFont


def render_frame(font, source, decoded, color):
    image = Image.new("RGB", (840, 460))
    draw = ImageDraw.Draw(image)
    draw.text((95, 48), source, font=font, fill=color)
    draw.text((95, 284), decoded, font=font, fill=color)
    return np.asarray(image)[:, :, ::-1]


class LatencyDigitRecognitionTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        try:
            cls.consolas = ImageFont.truetype("consola.ttf", 90)
            cls.cascadia = ImageFont.truetype("CascadiaMono.ttf", 90)
            cls.cascadia_small = ImageFont.truetype("CascadiaMono.ttf", 40)
        except OSError as error:
            raise unittest.SkipTest(
                "Requires installed Consolas and Cascadia Mono"
            ) from error
        cls.templates = DigitTemplates.generate()

    def test_matches_consolas_five_issue_102(self):
        frame = render_frame(self.consolas, "12345", "12340", (0, 255, 0))
        last_character_start = 95 + round(self.consolas.getlength("1234"))
        digit_mask = (frame[:230, last_character_start:, 1] > 120).astype(
            np.uint8
        ) * 255

        digit, _ = recognize_digit(digit_mask, self.templates)

        self.assertEqual(digit, "5")

    def test_reads_green_counters_in_both_fonts(self):
        cases = (
            ("consolas-90-issue-102", self.consolas, "12345", "12340", 12345, 12340, 5),
            ("cascadia-90", self.cascadia, "12345", "12340", 12345, 12340, 5),
            ("cascadia-40", self.cascadia_small, "41203", "41198", 41203, 41198, 5),
        )
        for (
            case_name,
            font,
            source_text,
            decoded_text,
            expected_source,
            expected_decoded,
            expected_latency,
        ) in cases:
            with self.subTest(case=case_name):
                frame = render_frame(font, source_text, decoded_text, (0, 255, 0))
                result = analyze_frame(frame, self.templates, 0, 0.0, 165)
                self.assertEqual(
                    (
                        result.format_mode,
                        result.source_frame,
                        result.decoded_frame,
                        result.latency_frames,
                    ),
                    ("green", expected_source, expected_decoded, expected_latency),
                )

    def test_reads_white_timestamps(self):
        frame = render_frame(
            self.cascadia, "01:23:45.678", "01:23:45.654", (255, 255, 255)
        )

        result = analyze_frame(frame, self.templates, 0, 0.0, 165)

        self.assertEqual(
            (
                result.format_mode,
                result.source_frame,
                result.decoded_frame,
                result.latency_milliseconds,
            ),
            ("timestamp", 5025678, 5025654, 24),
        )

    def test_preserves_white_timestamps_from_xr_recording(self):
        recording = (
            Path(__file__).resolve().parents[1] / "xr-latency-recording-20260514.mp4"
        )
        frame_index = 289  # A blended source digit was misread with both fonts.
        capture = cv2.VideoCapture(str(recording))
        try:
            self.assertTrue(capture.set(cv2.CAP_PROP_POS_FRAMES, frame_index))
            success, frame = capture.read()
            self.assertTrue(success)
        finally:
            capture.release()

        # Rendering can vary with the installed font version. Compare against
        # the same frame and font with only the legacy ten glyphs per scale.
        legacy_templates = DigitTemplates(
            templates={
                height: variants[:10]
                for height, variants in self.templates.templates.items()
            },
            heights=self.templates.heights,
        )
        legacy = analyze_frame(frame, legacy_templates, frame_index, 0.0, 165)
        result = analyze_frame(frame, self.templates, frame_index, 0.0, 165)

        self.assertEqual(legacy.format_mode, "timestamp")
        self.assertIsNotNone(legacy.latency_milliseconds)
        self.assertEqual(result, legacy)
