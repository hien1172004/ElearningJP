import unittest
from unittest import mock

from src.exam.public_urls import audio_url, image_base_url, image_url, public_base_url


class PublicUrlsTest(unittest.TestCase):
    def test_defaults_to_localhost_when_env_missing(self):
        with mock.patch.dict("os.environ", {}, clear=True):
            self.assertEqual(public_base_url(), "http://localhost:8000")
            self.assertEqual(image_url("a.png"), "http://localhost:8000/static/extracted_images/a.png")
            self.assertEqual(audio_url("q.mp3"), "http://localhost:8000/static/extracted_audio/q.mp3")

    def test_uses_public_base_url_and_strips_trailing_slash(self):
        with mock.patch.dict("os.environ", {"AI_PUBLIC_URL": "https://ai.example.com/"}, clear=True):
            self.assertEqual(image_url("a.png"), "https://ai.example.com/static/extracted_images/a.png")
            self.assertEqual(audio_url("q.mp3"), "https://ai.example.com/static/extracted_audio/q.mp3")

    def test_blank_public_url_falls_back_to_localhost(self):
        with mock.patch.dict("os.environ", {"AI_PUBLIC_URL": "   "}, clear=True):
            self.assertEqual(public_base_url(), "http://localhost:8000")

    def test_app_image_base_url_overrides_images_only(self):
        env = {
            "AI_PUBLIC_URL": "https://ai.example.com",
            "APP_IMAGE_BASE_URL": "https://cdn.example.com/img/",
        }
        with mock.patch.dict("os.environ", env, clear=True):
            self.assertEqual(image_base_url(), "https://cdn.example.com/img")
            self.assertEqual(audio_url("q.mp3"), "https://ai.example.com/static/extracted_audio/q.mp3")


if __name__ == "__main__":
    unittest.main()
