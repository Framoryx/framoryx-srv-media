import hashlib
from pathlib import Path
import shutil
import zipfile


def prepare(source, destination):
    candidates = [path for path in source.glob("*.jar") if not path.name.endswith("-plain.jar")]
    if len(candidates) != 1:
        raise ValueError("O build deve produzir exatamente um JAR executável.")
    jar = candidates[0]
    with zipfile.ZipFile(jar) as archive:
        names = archive.namelist()
        if not any(name.startswith("BOOT-INF/classes/") and name.endswith(".class") for name in names):
            raise ValueError("JAR sem classes de produção.")
        if not any(name.startswith("BOOT-INF/lib/") and name.endswith(".jar") for name in names):
            raise ValueError("JAR sem dependências de execução.")
    destination.mkdir(parents=True, exist_ok=True)
    target = destination / "framoryx-srv-media.jar"
    shutil.copyfile(jar, target)
    digest = hashlib.sha256(target.read_bytes()).hexdigest()
    (destination / "framoryx-srv-media.jar.sha256").write_text(f"{digest}  framoryx-srv-media.jar\n")
    print("JAR executável preservado com checksum SHA-256.")


if __name__ == "__main__":
    prepare(Path("build/libs"), Path("dist"))
