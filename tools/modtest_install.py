"""R140: copy chosen mods (results/modtest/jars/<slug>) into a Prism instance's mods folder with Prism's .index metadata
(so Prism's "check for updates" knows them). The caller backs the mods folder up first.
usage: python tools/modtest_install.py "<instance mods dir>" slug [slug ...]"""
import json, os, shutil, sys

HERE = os.path.dirname(os.path.abspath(__file__))
JARS = os.path.join(HERE, "..", "results", "modtest", "jars")


def q(s):
    return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"


def main():
    mods = sys.argv[1]
    man = json.load(open(os.path.join(JARS, "manifest.json")))
    os.makedirs(os.path.join(mods, ".index"), exist_ok=True)
    for slug in sys.argv[2:]:
        m = man[slug]
        src = os.path.join(JARS, slug, m["filename"])
        dst = os.path.join(mods, m["filename"])
        if os.path.exists(dst):
            print(f"{slug}: already there ({m['filename']})")
        else:
            shutil.copy2(src, dst)
        side = "client" if m["server_side"] == "unsupported" else "server" if m["client_side"] == "unsupported" else "both"
        gv = ", ".join(q(v) for v in m["game_versions"])
        toml = (f"filename = {q(m['filename'])}\nname = {q(m['title'])}\nside = {q(side)}\n"
                f"x-prismlauncher-loaders = [ 'fabric' ]\nx-prismlauncher-mc-versions = [ {gv} ]\n"
                f"x-prismlauncher-release-type = {q(m['version_type'])}\nx-prismlauncher-version-number = {q(m['version_number'])}\n\n"
                f"[download]\nhash = {q(m['sha512'])}\nhash-format = 'sha512'\nmode = 'url'\nurl = {q(m['url'])}\n\n"
                f"[update.modrinth]\nmod-id = {q(m['project_id'])}\nversion = {q(m['version_id'])}\n")
        open(os.path.join(mods, ".index", slug + ".pw.toml"), "w", newline="\n").write(toml)
        print(f"{slug}: {m['filename']} ({side})")


if __name__ == "__main__":
    main()
