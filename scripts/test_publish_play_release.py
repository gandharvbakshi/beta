import hashlib
import importlib.util
import sys
import warnings
import zipfile
from pathlib import Path
from unittest.mock import Mock

import pytest


SCRIPT = Path(__file__).with_name("publish_play_release.py")
SPEC = importlib.util.spec_from_file_location("publish_play_release_under_test", SCRIPT)
publish = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(publish)


HOSTED_CONFIG = b'{"version":1,"backend_base_url":"https://beta-backend-staging-kvuem5t7mq-el.a.run.app"}'


def make_aab(tmp_path, assets=(HOSTED_CONFIG,), dex=b""):
    aab = tmp_path / "fixture.aab"
    with warnings.catch_warnings():
        warnings.simplefilter("ignore", UserWarning)
        with zipfile.ZipFile(aab, "w") as archive:
            for asset in assets:
                if asset is None:
                    archive.writestr(publish.BACKEND_CONFIG_ASSET + "/", "")
                else:
                    archive.writestr(publish.BACKEND_CONFIG_ASSET, asset)
            if dex:
                archive.writestr("base/dex/classes.dex", dex)
    return aab


def test_hosted_runtime_asset_passes_even_with_incidental_loopback_dex_string(tmp_path):
    aab = make_aab(tmp_path, dex=b"http://127.0.0.1:8080 is not the runtime config")

    publish.validate_aab_backend_endpoint(aab)


@pytest.mark.parametrize("config", [
    b'{"version":1,"backend_base_url":"http://127.0.0.1:8080"}',
    b'{"version":1,"backend_base_url":"http://localhost:8080"}',
    b'{"version":1,"backend_base_url":"http://10.0.2.2:8080"}',
    b'{"version":1,"backend_base_url":"https://beta-backend-staging-kvuem5t7mq-el.a.run.app/"}',
    b'{"version":1,"backend_base_url":"https://beta-backend-staging-kvuem5t7mq-el.a.run.app?x=1"}',
    b'{"version":1,"backend_base_url":"https://user@beta-backend-staging-kvuem5t7mq-el.a.run.app"}',
    b'{"version":true,"backend_base_url":"https://beta-backend-staging-kvuem5t7mq-el.a.run.app"}',
    b'{"version":1.0,"backend_base_url":"https://beta-backend-staging-kvuem5t7mq-el.a.run.app"}',
    b'{"version":2,"backend_base_url":"https://beta-backend-staging-kvuem5t7mq-el.a.run.app"}',
    b'{"version":1,"backend_base_url":"https://beta-backend-staging-kvuem5t7mq-el.a.run.app","extra":true}',
    b'{"version":1,"version":1,"backend_base_url":"https://beta-backend-staging-kvuem5t7mq-el.a.run.app"}',
    b"\xff",
    b"not-json",
    b" " * (publish.BACKEND_CONFIG_MAX_BYTES + 1),
])
def test_rejects_unapproved_or_malformed_runtime_asset(tmp_path, config):
    aab = make_aab(tmp_path, assets=(config,))

    with pytest.raises(SystemExit):
        publish.validate_aab_backend_endpoint(aab)


@pytest.mark.parametrize("assets", [(), (HOSTED_CONFIG, HOSTED_CONFIG), (None,)])
def test_rejects_missing_duplicate_or_directory_runtime_asset(tmp_path, assets):
    aab = make_aab(tmp_path, assets=assets)

    with pytest.raises(SystemExit):
        publish.validate_aab_backend_endpoint(aab)


def test_publish_cli_rejects_loopback_asset_before_publisher_construction(tmp_path, monkeypatch):
    aab = make_aab(tmp_path, assets=(b'{"version":1,"backend_base_url":"http://127.0.0.1:8080"}',))
    credentials = tmp_path / "credentials.json"
    credentials.write_text("{}", encoding="utf-8")
    notes = tmp_path / "release-notes.txt"
    notes.write_text("Reviewed release notes.", encoding="utf-8")
    publisher_builder = Mock(side_effect=AssertionError("publisher must not be constructed"))
    edit_creator = Mock(side_effect=AssertionError("edit must not be created"))
    monkeypatch.setattr(publish, "build_publisher", publisher_builder)
    monkeypatch.setattr(publish, "create_edit", edit_creator)
    monkeypatch.setattr(sys, "argv", [
        str(SCRIPT), "publish", "--credentials", str(credentials), "--aab", str(aab),
        "--verified-aab-sha256", hashlib.sha256(aab.read_bytes()).hexdigest(),
        "--version-code", "1", "--listing-dir", str(tmp_path / "listing"),
        "--screenshots-dir", str(tmp_path / "screenshots"), "--release-name", "QA release",
        "--release-notes-file", str(notes),
    ])

    with pytest.raises(SystemExit, match="not the approved hosted endpoint"):
        publish.main()

    publisher_builder.assert_not_called()
    edit_creator.assert_not_called()


def test_direct_publish_mode_rejects_before_edit_creation(tmp_path, monkeypatch):
    aab = make_aab(tmp_path, assets=(b'{"version":1,"backend_base_url":"http://127.0.0.1:8080"}',))
    create_edit = Mock(side_effect=AssertionError("edit must not be created"))
    monkeypatch.setattr(publish, "create_edit", create_edit)

    with pytest.raises(SystemExit, match="not the approved hosted endpoint"):
        publish.publish_mode(
            publisher=object(), aab_path=aab, version_code=1,
            verified_aab_sha256=hashlib.sha256(aab.read_bytes()).hexdigest(),
            listing_dir=tmp_path / "listing", feature_graphic=None,
            screenshots_dir=tmp_path / "screenshots", release_name="QA release",
            release_notes="Reviewed release notes.",
        )

    create_edit.assert_not_called()


@pytest.mark.parametrize("name,notes", [
    ("", "Reviewed notes."),
    ("   ", "Reviewed notes."),
    ("A" * 51, "Reviewed notes."),
    ("Bad\nname", "Reviewed notes."),
    ("QA release", " \n\t"),
    ("QA release", "x" * 501),
    ("QA release", "Bad\x00note"),
    ("QA release", "\ufeffBOM note"),
])
def test_invalid_release_details_fail_before_edit_creation(tmp_path, monkeypatch, name, notes):
    create_edit = Mock(side_effect=AssertionError("edit must not be created"))
    monkeypatch.setattr(publish, "create_edit", create_edit)
    with pytest.raises(SystemExit, match="Release (name|notes)"):
        publish.publish_mode(
            publisher=object(), aab_path=tmp_path / "not-opened.aab", version_code=1,
            verified_aab_sha256="0" * 64,
            listing_dir=tmp_path / "listing", feature_graphic=None,
            screenshots_dir=tmp_path / "screenshots", release_name=name, release_notes=notes,
        )
    create_edit.assert_not_called()


def test_release_notes_file_requires_valid_utf8_and_applies_same_text_to_both_locales(tmp_path):
    notes_path = tmp_path / "notes.txt"
    notes_path.write_bytes("Reviewed ✓ release notes.".encode("utf-8"))
    release_name, notes = publish.load_release_details(" QA 14 ", notes_path)
    payload = publish.track_payload_for_version(14, release_name, notes)
    release = payload["releases"][0]
    assert release["name"] == "QA 14"
    assert [item["language"] for item in release["releaseNotes"]] == ["en-US", "en-GB"]
    assert [item["text"] for item in release["releaseNotes"]] == [notes, notes]

    notes_path.write_bytes(b"\xff invalid UTF-8")
    with pytest.raises(SystemExit, match="plain UTF-8"):
        publish.load_release_details("QA 14", notes_path)


def test_publish_cli_rejects_invalid_notes_before_publisher_construction(tmp_path, monkeypatch):
    credentials = tmp_path / "credentials.json"
    credentials.write_text("{}", encoding="utf-8")
    aab = make_aab(tmp_path)
    notes = tmp_path / "notes.txt"
    notes.write_text("x" * 501, encoding="utf-8")
    publisher_builder = Mock(side_effect=AssertionError("publisher must not be constructed"))
    monkeypatch.setattr(publish, "build_publisher", publisher_builder)
    monkeypatch.setattr(sys, "argv", [
        str(SCRIPT), "publish", "--credentials", str(credentials), "--aab", str(aab),
        "--verified-aab-sha256", hashlib.sha256(aab.read_bytes()).hexdigest(),
        "--version-code", "1", "--listing-dir", str(tmp_path / "listing"),
        "--screenshots-dir", str(tmp_path / "screenshots"), "--release-name", "QA release",
        "--release-notes-file", str(notes),
    ])
    with pytest.raises(SystemExit, match="1..500"):
        publish.main()
    publisher_builder.assert_not_called()


@pytest.fixture
def signed_aab(tmp_path, monkeypatch):
    aab = make_aab(tmp_path, dex=b"verified")
    with zipfile.ZipFile(aab, "a") as archive:
        archive.writestr("META-INF/UPLOAD.SF", "synthetic signature")
    original = aab.read_bytes()

    def verify(command, **kwargs):
        assert command[:2] == ["jarsigner", "-verify"]
        copy_path = Path(command[2])
        assert copy_path != aab and copy_path.read_bytes() == original
        return Mock(returncode=0, stdout="jar verified.")

    monkeypatch.setattr(publish.shutil, "which", Mock(return_value="jarsigner"))
    monkeypatch.setattr(publish, "subprocess", Mock(run=Mock(side_effect=verify)))
    monkeypatch.setattr(publish, "load_listing_payloads", Mock(return_value={}))
    monkeypatch.setattr(publish, "update_listings", Mock())
    monkeypatch.setattr(publish, "update_screenshots", Mock())
    monkeypatch.setattr(publish, "build_publisher", Mock())
    return aab


def publish_args(aab, digest, draft, *, bundle_only=False):
    credentials = aab.with_name("credentials.json")
    credentials.write_text("{}", encoding="utf-8")
    notes = aab.with_name("notes.txt")
    notes.write_text("Reviewed notes.", encoding="utf-8")
    return [
        str(SCRIPT), "publish", "--credentials", str(credentials), "--aab", str(aab),
        "--version-code", "1", "--release-name", "QA release",
        *(["--bundle-only"] if bundle_only else
          ["--listing-dir", str(aab.parent), "--screenshots-dir", str(aab.parent)]),
        "--release-notes-file", str(notes),
        *(["--verified-aab-sha256", digest] if digest is not None else []),
        *(["--draft"] if draft else []),
    ]


@pytest.mark.parametrize("option", ["--listing-dir", "--screenshots-dir", "--feature-graphic"])
def test_bundle_only_rejects_store_options_before_publisher(signed_aab, monkeypatch, option):
    args = publish_args(signed_aab, "0" * 64, False, bundle_only=True)
    monkeypatch.setattr(sys, "argv", [*args, option, str(signed_aab.parent)])
    with pytest.raises(SystemExit, match="--bundle-only cannot be combined"):
        publish.main()
    publish.build_publisher.assert_not_called()


@pytest.mark.parametrize("omitted", ["--listing-dir", "--screenshots-dir"])
def test_store_paths_still_required_without_bundle_only(signed_aab, monkeypatch, omitted):
    args = publish_args(signed_aab, "0" * 64, False)
    index = args.index(omitted)
    del args[index:index + 2]
    monkeypatch.setattr(sys, "argv", args)
    with pytest.raises(SystemExit, match="required unless using --bundle-only"):
        publish.main()
    publish.build_publisher.assert_not_called()


@pytest.mark.parametrize("draft", [False, True])
@pytest.mark.parametrize("digest", [None, "f" * 63, "z" * 64, "0" * 64],
                         ids=["missing", "short", "nonhex", "stale"])
def test_digest_required_before_publisher_or_edit(signed_aab, monkeypatch, capsys, draft, digest):
    monkeypatch.setattr(sys, "argv", publish_args(signed_aab, digest, draft))
    monkeypatch.setattr(publish, "create_edit", Mock(side_effect=AssertionError("unexpected edit")))
    with pytest.raises(SystemExit) as rejected:
        publish.main()
    assert "sha256" in (str(rejected.value) + capsys.readouterr().err).lower().replace("-", "")
    publish.build_publisher.assert_not_called()

    kwargs = {} if digest is None else {"verified_aab_sha256": digest}
    failure = (TypeError, "verified_aab_sha256") if digest is None else (SystemExit, "(?i)sha-?256")
    with pytest.raises(failure[0], match=failure[1]):
        publish.publish_mode(
            publisher=Mock(), aab_path=signed_aab, version_code=1, draft=draft,
            listing_dir=signed_aab.parent, feature_graphic=None, screenshots_dir=signed_aab.parent,
            release_name="QA release", release_notes="Reviewed notes.", **kwargs,
        )
    publish.create_edit.assert_not_called()


@pytest.mark.parametrize("draft", [False, True])
@pytest.mark.parametrize("wrong_receipt", [False, True])
@pytest.mark.parametrize("bundle_only", [False, True])
def test_upload_binds_verified_bytes_even_if_path_replaced(
    signed_aab, monkeypatch, draft, wrong_receipt, bundle_only,
):
    original = signed_aab.read_bytes()
    replacement = original + b"changed after verification"
    digest = hashlib.sha256(original).hexdigest()
    monkeypatch.setattr(sys, "argv", publish_args(signed_aab, digest.upper(), draft, bundle_only=bundle_only))
    monkeypatch.setattr(publish, "ensure_version_is_unused", lambda *_: signed_aab.write_bytes(replacement))
    edits = publish.build_publisher.return_value.edits.return_value
    edits.insert.return_value.execute.return_value = {"id": "mock-edit"}
    upload = edits.bundles.return_value.upload
    upload.return_value.execute.return_value = {
        "versionCode": 1, "sha256": hashlib.sha256(replacement).hexdigest() if wrong_receipt else digest,
    }
    track = edits.tracks.return_value.update
    track.return_value.execute.return_value = {}

    if wrong_receipt:
        with pytest.raises(SystemExit, match="(?i)sha-?256"):
            publish.main()
        publish.update_listings.assert_not_called()
        publish.update_screenshots.assert_not_called()
        track.assert_not_called()
        edits.commit.assert_not_called()
        edits.delete.assert_called_once_with(packageName=publish.PACKAGE_NAME, editId="mock-edit")
        edits.delete.return_value.execute.assert_called_once_with()
    else:
        publish.main()
        assert track.call_args.kwargs["track"] == "beta"
        release = track.call_args.kwargs["body"]["releases"][0]
        assert release["status"] == ("draft" if draft else "completed")
        edits.validate.return_value.execute.assert_called_once_with()
        edits.commit.return_value.execute.assert_called_once_with()
        edits.delete.assert_not_called()
        if not bundle_only:
            publish.update_listings.assert_called_once()
            publish.update_screenshots.assert_called_once()

    if bundle_only:
        publish.load_listing_payloads.assert_not_called()
        publish.update_listings.assert_not_called()
        publish.update_screenshots.assert_not_called()
        edits.listings.assert_not_called()
        edits.images.assert_not_called()

    publish.subprocess.run.assert_called_once()
    assert not Path(publish.subprocess.run.call_args.args[0][2]).exists()
    assert signed_aab.read_bytes() == replacement
    upload.assert_called_once()
    media = upload.call_args.kwargs["media_body"]
    assert isinstance(media, publish.MediaIoBaseUpload)
    assert media.size() == len(original)
    assert media.getbytes(0, media.size()) == original
