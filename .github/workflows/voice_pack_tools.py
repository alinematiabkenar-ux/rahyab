#!/usr/bin/env python3
"""Helper utilities for .github/workflows/build-voice-packs.yml (VOICE3 W1)."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import tarfile
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

RELEASE_BASE_URL = (
    "https://github.com/alinematiabkenar-ux/rahyab/releases/download/voices-extra"
)
GYRO_REF_URL = (
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/"
    "vits-piper-fa_IR-gyro-medium.tar.bz2"
)
KARIM_BASE_URL = "https://huggingface.co/karim23657/persian-tts-vits/resolve/main"
KARIM_README_URL = "https://huggingface.co/karim23657/persian-tts-vits/raw/main/README.md"

TEST_SENTENCE_A = "در سیصد متری، در چراغ راهنمایی دوم به راست بپیچید."
TEST_SENTENCE_B = (
    "به راست بپیچید به اُک اِسْتْریت. وارد آی فایْو شوید به سمت پُرْتْلِنْد."
)

MIN_DURATION_SEC = 1.0
MIN_PEAK_AMPLITUDE = 0.05

CANDIDATES: list[dict[str, Any]] = [
    {
        "id": "fa-mana",
        "type": "piper",
        "displayNameEn": "Mana",
        "displayNameFa": "مانا",
        "gender": "unknown",
        "onnxUrl": "https://huggingface.co/MahtaFetrat/Mana-Persian-Piper/resolve/main/fa_IR-mana-medium.onnx",
        "jsonUrl": "https://huggingface.co/MahtaFetrat/Mana-Persian-Piper/resolve/main/fa_IR-mana-medium.onnx.json",
        "sourceUrl": "https://huggingface.co/MahtaFetrat/Mana-Persian-Piper",
        "license": "MIT (data CC0-1.0)",
    },
    {
        "id": "fa-karim-female1",
        "type": "coqui",
        "folder": "persian-tts-female1-vits-coqui",
        "displayNameEn": "Karim Female 1",
        "displayNameFa": "کریم زن ۱",
        "gender": "female",
        "sourceUrl": "https://huggingface.co/karim23657/persian-tts-vits/tree/main/persian-tts-female1-vits-coqui",
    },
    {
        "id": "fa-karim-male1",
        "type": "coqui",
        "folder": "persian-tts-male1-vits-coqui",
        "displayNameEn": "Karim Male 1",
        "displayNameFa": "کریم مرد ۱",
        "gender": "male",
        "sourceUrl": "https://huggingface.co/karim23657/persian-tts-vits/tree/main/persian-tts-male1-vits-coqui",
    },
    {
        "id": "fa-karim-informal-female",
        "type": "coqui",
        "folder": "female-GPTInformal-coqui-vits",
        "displayNameEn": "Karim Informal Female",
        "displayNameFa": "کریم زن محاوره‌ای",
        "gender": "female",
        "sourceUrl": "https://huggingface.co/karim23657/persian-tts-vits/tree/main/female-GPTInformal-coqui-vits",
    },
    {
        "id": "fa-karim-male-giti",
        "type": "coqui",
        "folder": "male-SmartGitiCorp-coqui-vits",
        "displayNameEn": "Karim Male Giti",
        "displayNameFa": "کریم مرد گیتی",
        "gender": "male",
        "sourceUrl": "https://huggingface.co/karim23657/persian-tts-vits/tree/main/male-SmartGitiCorp-coqui-vits",
    },
    {
        "id": "fa-karim-female",
        "type": "coqui",
        "folder": "female-female-coqui-vits",
        "displayNameEn": "Karim Female",
        "displayNameFa": "کریم زن",
        "gender": "female",
        "sourceUrl": "https://huggingface.co/karim23657/persian-tts-vits/tree/main/female-female-coqui-vits",
    },
    {
        "id": "fa-karim-male",
        "type": "coqui",
        "folder": "male-male-coqui-vits",
        "displayNameEn": "Karim Male",
        "displayNameFa": "کریم مرد",
        "gender": "male",
        "sourceUrl": "https://huggingface.co/karim23657/persian-tts-vits/tree/main/male-male-coqui-vits",
    },
]


def format_tokens_from_phoneme_id_map(phoneme_id_map: dict[str, Any]) -> str:
    """Convert Piper phoneme_id_map into sherpa-onnx tokens.txt lines ('<symbol> <id>')."""
    entries: list[tuple[int, str]] = []
    for symbol, ids in phoneme_id_map.items():
        if not symbol or "\n" in symbol or "\r" in symbol:
            continue
        if isinstance(ids, list):
            if not ids:
                continue
            first_id = int(ids[0])
        else:
            first_id = int(ids)
        entries.append((first_id, symbol))
    entries.sort(key=lambda item: (item[0], item[1]))
    return "".join(f"{symbol} {token_id}\n" for token_id, symbol in entries)


def write_tokens_from_phoneme_id_map(
    phoneme_id_map: dict[str, Any], out_path: Path
) -> int:
    content = format_tokens_from_phoneme_id_map(phoneme_id_map)
    out_path.write_text(content, encoding="utf-8")
    return len(content.splitlines())


def build_piper_metadata_overrides(
    gyro_meta: dict[str, str], piper_cfg: dict[str, Any]
) -> dict[str, str]:
    """Copy gyro ONNX metadata_props and override sample_rate, n_speakers, language, voice."""
    meta = dict(gyro_meta)
    audio = piper_cfg.get("audio") or {}
    if "sample_rate" in audio:
        meta["sample_rate"] = str(audio["sample_rate"])
    elif "sample_rate" in piper_cfg:
        meta["sample_rate"] = str(piper_cfg["sample_rate"])

    if "num_speakers" in piper_cfg:
        meta["n_speakers"] = str(piper_cfg["num_speakers"])
    elif "n_speakers" in piper_cfg:
        meta["n_speakers"] = str(piper_cfg["n_speakers"])

    lang_field = piper_cfg.get("language")
    if isinstance(lang_field, dict) and lang_field.get("name_english"):
        meta["language"] = str(lang_field["name_english"])
    elif isinstance(lang_field, str) and lang_field.strip():
        meta["language"] = lang_field.strip()

    espeak = piper_cfg.get("espeak") or {}
    if isinstance(espeak, dict) and espeak.get("voice"):
        meta["voice"] = str(espeak["voice"])
    return meta


def download_file(url: str, dest: Path) -> tuple[bool, str]:
    dest.parent.mkdir(parents=True, exist_ok=True)
    req = urllib.request.Request(url, headers={"User-Agent": "RahYab-VoiceBuilder/1.0"})
    try:
        with urllib.request.urlopen(req, timeout=180) as resp, dest.open("wb") as out:
            shutil.copyfileobj(resp, out)
        return True, ""
    except urllib.error.HTTPError as e:
        return False, f"HTTP {e.code} for {url}"
    except Exception as e:
        return False, f"Download error for {url}: {e}"


def detect_karim_license() -> str:
    default_license = "license not stated, personal use"
    req = urllib.request.Request(
        KARIM_README_URL, headers={"User-Agent": "RahYab-VoiceBuilder/1.0"}
    )
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            text = resp.read().decode("utf-8", errors="replace")
    except Exception:
        return default_license
    m = re.search(r"(?m)^license\s*:\s*([^\n#]+)", text)
    if m:
        val = m.group(1).strip().strip("'\"")
        if val and val.lower() not in {"other", "unknown", "none"}:
            return val
    return default_license


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def prepare_reference(work_dir: Path) -> None:
    import onnx

    ref_dir = work_dir / "ref"
    ref_dir.mkdir(parents=True, exist_ok=True)
    archive = ref_dir / "gyro.tar.bz2"
    ok, err = download_file(GYRO_REF_URL, archive)
    if not ok:
        raise RuntimeError(f"Failed to download gyro reference: {err}")
    with tarfile.open(archive, "r:bz2") as tf:
        tf.extractall(ref_dir)

    espeak_dirs = list(ref_dir.rglob("espeak-ng-data"))
    onnx_files = list(ref_dir.rglob("*.onnx"))
    if not espeak_dirs or not onnx_files:
        raise RuntimeError("Gyro reference archive missing espeak-ng-data or .onnx")

    target_espeak = ref_dir / "espeak-ng-data"
    if espeak_dirs[0].resolve() != target_espeak.resolve():
        if target_espeak.exists():
            shutil.rmtree(target_espeak)
        shutil.copytree(espeak_dirs[0], target_espeak)

    model = onnx.load(str(onnx_files[0]), load_external_data=False)
    meta = {p.key: p.value for p in model.metadata_props}
    (ref_dir / "gyro_meta.json").write_text(
        json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(f"Prepared gyro reference: {len(meta)} metadata keys, espeak-ng-data ready.")


def write_result(work_dir: Path, payload: dict[str, Any]) -> None:
    res_dir = work_dir / "results"
    res_dir.mkdir(parents=True, exist_ok=True)
    (res_dir / f"{payload['id']}.json").write_text(
        json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8"
    )


def synthesize_and_verify(
    model_path: Path, tokens_path: Path, data_dir: str, sample_wav_path: Path
) -> tuple[bool, str, float]:
    import numpy as np
    import sherpa_onnx
    import soundfile as sf

    tts_config = sherpa_onnx.OfflineTtsConfig(
        model=sherpa_onnx.OfflineTtsModelConfig(
            vits=sherpa_onnx.OfflineTtsVitsModelConfig(
                model=str(model_path),
                lexicon="",
                tokens=str(tokens_path),
                data_dir=data_dir,
            ),
            provider="cpu",
            num_threads=2,
            debug=False,
        ),
        max_num_sentences=1,
    )
    tts = sherpa_onnx.OfflineTts(tts_config)

    t0 = time.monotonic()
    audio_a = tts.generate(TEST_SENTENCE_A, sid=0, speed=1.0)
    audio_b = tts.generate(TEST_SENTENCE_B, sid=0, speed=1.0)
    synth_sec = time.monotonic() - t0

    sr_a = int(audio_a.sample_rate)
    sr_b = int(audio_b.sample_rate)
    arr_a = np.asarray(audio_a.samples, dtype=np.float32)
    arr_b = np.asarray(audio_b.samples, dtype=np.float32)

    dur_a = (len(arr_a) / sr_a) if sr_a > 0 else 0.0
    dur_b = (len(arr_b) / sr_b) if sr_b > 0 else 0.0
    peak_a = float(np.max(np.abs(arr_a))) if len(arr_a) > 0 else 0.0
    peak_b = float(np.max(np.abs(arr_b))) if len(arr_b) > 0 else 0.0

    if not (np.all(np.isfinite(arr_a)) and np.all(np.isfinite(arr_b))):
        return False, "Non-finite PCM samples produced", synth_sec
    if dur_a <= MIN_DURATION_SEC or dur_b <= MIN_DURATION_SEC:
        return (
            False,
            f"Too short (a={dur_a:.2f}s, b={dur_b:.2f}s, min>{MIN_DURATION_SEC:.1f}s)",
            synth_sec,
        )
    if peak_a <= MIN_PEAK_AMPLITUDE or peak_b <= MIN_PEAK_AMPLITUDE:
        return (
            False,
            f"Peak amplitude too low (a={peak_a:.4f}, b={peak_b:.4f}, min>{MIN_PEAK_AMPLITUDE})",
            synth_sec,
        )

    pause = np.zeros(int(sr_a * 0.35), dtype=np.float32)
    combined = np.concatenate([arr_a, pause, arr_b])
    sample_wav_path.parent.mkdir(parents=True, exist_ok=True)
    sf.write(str(sample_wav_path), combined, sr_a, subtype="PCM_16")
    return True, f"a={dur_a:.2f}s/peak={peak_a:.2f}, b={dur_b:.2f}s/peak={peak_b:.2f}", synth_sec


def build_candidate(work_dir: Path, candidate_id: str) -> None:
    import onnx

    spec = next((c for c in CANDIDATES if c["id"] == candidate_id), None)
    if spec is None:
        raise ValueError(f"Unknown candidate id: {candidate_id}")

    stage_root = work_dir / "stage" / candidate_id
    if stage_root.exists():
        shutil.rmtree(stage_root)
    pack_dir = stage_root / candidate_id
    pack_dir.mkdir(parents=True, exist_ok=True)
    out_dir = work_dir / "out"
    out_dir.mkdir(parents=True, exist_ok=True)

    has_espeak = False
    license_text = spec.get("license") or detect_karim_license()

    try:
        if spec["type"] == "piper":
            json_path = stage_root / "model.onnx.json"
            ok_j, err_j = download_file(spec["jsonUrl"], json_path)
            if not ok_j:
                write_result(work_dir, {"id": candidate_id, "status": "SKIP", "reason": err_j})
                return
            cfg = json.loads(json_path.read_text(encoding="utf-8"))
            phoneme_type = cfg.get("phoneme_type") or "espeak"
            if str(phoneme_type).lower() != "espeak":
                write_result(
                    work_dir,
                    {
                        "id": candidate_id,
                        "status": "SKIP",
                        "reason": f"Unsupported phoneme_type '{phoneme_type}' (only espeak supported)",
                    },
                )
                return

            model_path = pack_dir / "fa_IR-mana-medium.onnx"
            ok_m, err_m = download_file(spec["onnxUrl"], model_path)
            if not ok_m:
                write_result(work_dir, {"id": candidate_id, "status": "SKIP", "reason": err_m})
                return

            tokens_path = pack_dir / "tokens.txt"
            phoneme_id_map = cfg.get("phoneme_id_map") or {}
            if not phoneme_id_map:
                write_result(
                    work_dir,
                    {"id": candidate_id, "status": "FAIL", "reason": "Empty phoneme_id_map in json"},
                )
                return
            write_tokens_from_phoneme_id_map(phoneme_id_map, tokens_path)

            ref_espeak = work_dir / "ref" / "espeak-ng-data"
            shutil.copytree(ref_espeak, pack_dir / "espeak-ng-data")
            has_espeak = True

            gyro_meta = json.loads((work_dir / "ref" / "gyro_meta.json").read_text(encoding="utf-8"))
            merged_meta = build_piper_metadata_overrides(gyro_meta, cfg)
            model = onnx.load(str(model_path))
            del model.metadata_props[:]
            for k, v in merged_meta.items():
                prop = model.metadata_props.add()
                prop.key = str(k)
                prop.value = str(v)
            onnx.save(model, str(model_path))
        else:
            folder = spec["folder"]
            model_path = pack_dir / "model.onnx"
            tokens_path = pack_dir / "tokens.txt"
            ok_m, err_m = download_file(f"{KARIM_BASE_URL}/{folder}/model.onnx", model_path)
            if not ok_m:
                write_result(work_dir, {"id": candidate_id, "status": "SKIP", "reason": f"No model.onnx ({err_m})"})
                return
            ok_t, err_t = download_file(f"{KARIM_BASE_URL}/{folder}/tokens.txt", tokens_path)
            if not ok_t:
                write_result(work_dir, {"id": candidate_id, "status": "SKIP", "reason": f"No tokens.txt ({err_t})"})
                return
            has_espeak = False

        sample_name = f"sample-{candidate_id}.wav"
        sample_path = out_dir / sample_name
        data_dir = str(pack_dir / "espeak-ng-data") if has_espeak else ""
        passed, detail, synth_sec = synthesize_and_verify(
            model_path, tokens_path, data_dir, sample_path
        )
        if not passed:
            if sample_path.exists():
                sample_path.unlink()
            write_result(
                work_dir,
                {
                    "id": candidate_id,
                    "status": "FAIL",
                    "reason": detail,
                    "synthesisSec": round(synth_sec, 3),
                },
            )
            return

        (pack_dir / "LICENSE.txt").write_text(
            f"Voice ID: {candidate_id}\n"
            f"Source URL: {spec['sourceUrl']}\n"
            f"License: {license_text}\n",
            encoding="utf-8",
        )

        tar_name = f"{candidate_id}.tar.bz2"
        tar_path = out_dir / tar_name
        with tarfile.open(tar_path, "w:bz2") as tf:
            tf.add(pack_dir, arcname=candidate_id)

        size_bytes = tar_path.stat().st_size
        digest = sha256_file(tar_path)
        write_result(
            work_dir,
            {
                "id": candidate_id,
                "status": "PASS",
                "reason": detail,
                "sizeBytes": size_bytes,
                "sha256": digest,
                "hasEspeakData": has_espeak,
                "license": license_text,
                "synthesisSec": round(synth_sec, 3),
                "archiveFile": tar_name,
                "sampleFile": sample_name,
            },
        )
        print(f"PASS {candidate_id}: {size_bytes} bytes, {synth_sec:.2f}s ({detail})")
    except Exception as exc:
        write_result(
            work_dir,
            {"id": candidate_id, "status": "FAIL", "reason": f"{type(exc).__name__}: {exc}"},
        )
        print(f"FAIL {candidate_id}: {exc}")


def finalize_outputs(work_dir: Path, version_date: str) -> None:
    res_dir = work_dir / "results"
    out_dir = work_dir / "out"
    out_dir.mkdir(parents=True, exist_ok=True)

    voices: list[dict[str, Any]] = []
    rows = [
        "# Extra Persian Voices Build Report",
        "",
        f"Build date: `{version_date}`",
        "",
        "| ID | Status | Reason | Size | Synthesis Time | Sample |",
        "|---|---|---|---|---|---|",
    ]

    for spec in CANDIDATES:
        cid = spec["id"]
        rfile = res_dir / f"{cid}.json"
        if rfile.exists():
            res = json.loads(rfile.read_text(encoding="utf-8"))
        else:
            res = {"id": cid, "status": "FAIL", "reason": "Step crashed before writing result"}

        status = res.get("status", "FAIL")
        reason = str(res.get("reason", "")).replace("|", "/")
        size_bytes = res.get("sizeBytes")
        size_str = f"{size_bytes / (1024 * 1024):.1f} MB" if isinstance(size_bytes, int) else "-"
        synth_sec = res.get("synthesisSec")
        synth_str = f"{synth_sec:.2f} s" if isinstance(synth_sec, (int, float)) else "-"
        sample_file = res.get("sampleFile") or "-"
        rows.append(f"| `{cid}` | **{status}** | {reason} | {size_str} | {synth_str} | {sample_file} |")

        if status == "PASS":
            archive_file = res["archiveFile"]
            voices.append(
                {
                    "id": cid,
                    "displayNameEn": spec["displayNameEn"],
                    "displayNameFa": spec["displayNameFa"],
                    "gender": spec["gender"],
                    "kind": "VITS",
                    "url": f"{RELEASE_BASE_URL}/{archive_file}",
                    "sizeBytes": int(size_bytes),
                    "sha256": res["sha256"],
                    "hasEspeakData": bool(res["hasEspeakData"]),
                    "license": res["license"],
                    "sampleUrl": f"{RELEASE_BASE_URL}/{sample_file}",
                }
            )

    manifest = {"version": version_date, "voices": voices}
    (out_dir / "voice_manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    (out_dir / "report.md").write_text("\n".join(rows) + "\n", encoding="utf-8")
    print(f"Finalized manifest with {len(voices)} passing voices.")


def main() -> None:
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="cmd", required=True)
    p_ref = sub.add_parser("prepare-ref")
    p_ref.add_argument("--work-dir", required=True)

    p_cand = sub.add_parser("build-candidate")
    p_cand.add_argument("--work-dir", required=True)
    p_cand.add_argument("--id", required=True)

    p_fin = sub.add_parser("finalize")
    p_fin.add_argument("--work-dir", required=True)
    p_fin.add_argument("--version", required=True)

    args = parser.parse_args()
    work = Path(args.work_dir)
    if args.cmd == "prepare-ref":
        prepare_reference(work)
    elif args.cmd == "build-candidate":
        build_candidate(work, args.id)
    elif args.cmd == "finalize":
        finalize_outputs(work, args.version)


if __name__ == "__main__":
    main()
