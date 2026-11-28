import io
import os
import unittest
from unittest.mock import patch

from PIL import Image

from tools.sticker_fiesta import matrix
from tools.sticker_fiesta.model import Pack, Sticker, TransferError


def png():
    with io.BytesIO() as buffer:
        Image.new("RGBA", (512, 512), "orange").save(buffer, "PNG")
        return buffer.getvalue()


class MatrixTransferTests(unittest.TestCase):
    def setUp(self):
        environment = patch.dict(os.environ, {
            "MATRIX_HOMESERVER": "https://client.example.org",
            "MATRIX_ACCESS_TOKEN": "fixture-token",
        })
        environment.start()
        self.addCleanup(environment.stop)

    def test_reads_named_pack_via_authenticated_media_and_reuses_cover(self):
        image = png()
        state = {
            "images": {
                "zebra": {"url": "mxc://media.example.org:8448/first", "body": "A zebra"},
                "aardvark": {"url": "mxc://media.example.org/second"},
            },
            "pack": {
                "display_name": "Animals",
                "attribution": "Artist",
                "avatar_url": "mxc://media.example.org:8448/first",
                "usage": ["sticker"],
            },
        }
        headers = {"Authorization": "Bearer fixture-token"}
        requests = []

        def fetch(url, **options):
            requests.append((url, options["headers"], options["follow_redirects"]))
            return image

        with patch.object(matrix, "json_request", return_value=state) as state_request:
            with patch.object(matrix, "request", side_effect=fetch):
                pack = matrix.read("matrix:!animals:example.org#Spring%20Pack")

        state_request.assert_called_once_with(
            "https://client.example.org/_matrix/client/v3/rooms/"
            "%21animals%3Aexample.org/state/m.room.image_pack/Spring%20Pack",
            headers=headers,
        )
        self.assertEqual(requests, [
            ("https://client.example.org/_matrix/client/v1/media/download/media.example.org%3A8448/first", headers, True),
            ("https://client.example.org/_matrix/client/v1/media/download/media.example.org/second", headers, True),
        ])
        self.assertEqual((pack.title, pack.publisher), ("Animals", "Artist"))
        self.assertEqual([(item.name, item.format, item.description) for item in pack.stickers], [
            ("zebra", "png", "A zebra"),
            ("aardvark", "png", ""),
        ])
        self.assertEqual(pack.cover, image)

    def test_rejects_invalid_media_before_downloading_any_image(self):
        for uri in (
            "https://other.example.org/asset.png",
            "mxc://media.example.org/%2e%2e",
            "mxc://user@media.example.org/asset",
            "mxc://media.example.org/asset?other=1",
        ):
            with self.subTest(uri=uri):
                state = {
                    "images": {
                        "valid": {"url": "mxc://media.example.org/image"},
                        "invalid": {"url": uri},
                    },
                }
                with patch.object(matrix, "json_request", return_value=state):
                    with patch.object(matrix, "request") as download:
                        with self.assertRaises(TransferError):
                            matrix.read("!animals:example.org")
                download.assert_not_called()

    def test_reads_default_room_name_and_avatar(self):
        image = png()
        with patch.object(matrix, "json_request", side_effect=[
            {"images": {"cat": {"url": "mxc://media.example.org/image"}}},
            {"name": "Animals"},
            {"url": "mxc://media.example.org/image"},
        ]) as state_request:
            with patch.object(matrix, "request", return_value=image) as download:
                pack = matrix.read("!newroomid")

        self.assertEqual([request.args[0].rsplit("/state/", 1)[1] for request in state_request.call_args_list], [
            "m.room.image_pack/", "m.room.name", "m.room.avatar",
        ])
        self.assertEqual(pack.title, "Animals")
        self.assertEqual(pack.cover, image)
        download.assert_called_once()

    def test_publishes_one_state_event_after_uploading_shared_media(self):
        with io.BytesIO() as buffer:
            frames = [Image.new("RGBA", (512, 512), color) for color in ("orange", "blue")]
            frames[0].save(buffer, "PNG", save_all=True, append_images=frames[1:], duration=80, loop=0)
            image = buffer.getvalue()
        pack = Pack("Animals", "Artist", (
            Sticker("Dancing cat", image, "apng", description="A cat dancing"),
            Sticker("Dancing-cat", image, "apng"),
        ), cover=image)

        with patch.object(matrix, "json_request", side_effect=[
            {"m.upload.size": 5000000},
            {"content_uri": "mxc://media.example.org/cat"},
            {"event_id": "$new-event"},
        ]) as send:
            event_id = matrix.write(pack, "matrix:!animals:example.org#sticker%2Fpack")

        self.assertEqual(event_id, "$new-event")
        config, upload, publish = send.call_args_list
        self.assertEqual(config.args[0], "https://client.example.org/_matrix/client/v1/media/config")
        self.assertEqual(upload.args[0], "https://client.example.org/_matrix/media/v3/upload")
        self.assertEqual(upload.kwargs, {
            "method": "POST",
            "headers": {"Authorization": "Bearer fixture-token", "Content-Type": "image/apng"},
            "data": image,
            "query": {"filename": "Dancing-cat.apng"},
        })
        self.assertEqual(publish.args[0], "https://client.example.org/_matrix/client/v3/rooms/"
                                         "%21animals%3Aexample.org/state/m.room.image_pack/sticker%2Fpack")
        self.assertEqual(publish.kwargs["method"], "PUT")
        payload = publish.kwargs["payload"]
        self.assertEqual(payload["pack"], {
            "display_name": "Animals", "attribution": "Artist", "usage": ["sticker"],
            "avatar_url": "mxc://media.example.org/cat",
        })
        images = payload["images"]
        self.assertEqual(list(images), ["Dancing-cat", "Dancing-cat-2"])
        self.assertEqual(images["Dancing-cat"], {
            "url": "mxc://media.example.org/cat", "body": "A cat dancing",
            "info": {"mimetype": "image/apng", "size": len(image), "w": 512, "h": 512, "is_animated": True},
        })

    def test_validates_images_and_event_size_before_uploads(self):
        image = png()
        packs = (
            Pack("Animals", "Artist", (Sticker("cat", image, "png"), Sticker("dog", b"tgs", "tgs"))),
            Pack("Animals", "Artist", tuple(
                Sticker(f"animal-{index}", image, "png", description="é" * 1024) for index in range(40)
            )),
        )
        for pack in packs:
            with self.subTest(count=len(pack.stickers)):
                with patch.object(matrix, "json_request") as send:
                    with self.assertRaises(TransferError):
                        matrix.write(pack, "!animals:example.org")
                send.assert_not_called()

    def test_obeys_homeserver_upload_limit_before_mutation(self):
        image = png()
        pack = Pack("Animals", "Artist", (Sticker("cat", image, "png"),))
        with patch.object(matrix, "json_request", return_value={"m.upload.size": len(image) - 1}) as send:
            with self.assertRaisesRegex(TransferError, "upload limit"):
                matrix.write(pack, "!animals:example.org")

        send.assert_called_once_with(
            "https://client.example.org/_matrix/client/v1/media/config",
            headers={"Authorization": "Bearer fixture-token"},
        )

    def test_upload_failure_leaves_room_state_unmodified(self):
        image = png()
        pack = Pack("Animals", "Artist", (Sticker("cat", image, "png"),))
        with patch.object(matrix, "json_request", side_effect=[{}, TransferError("upload failed")]) as send:
            with self.assertRaisesRegex(TransferError, "upload failed"):
                matrix.write(pack, "!animals:example.org")

        self.assertEqual([call.kwargs.get("method", "GET") for call in send.call_args_list], ["GET", "POST"])
