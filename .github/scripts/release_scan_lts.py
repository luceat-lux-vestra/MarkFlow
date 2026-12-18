"""Bind new resolver job evidence to the immutable scanner workflow revision."""
RESOLVER_JOB = "java-lts / resolve"
CALL = "  java-lts:\n    uses: $/.github/workflows/java-lts.yml\n    permissions: {}\n"


def expects_resolver(source):
    if "java-lts" not in source:
        return False
    if source.count(CALL) != 1 or "\njobs:\n" + CALL not in source:
        raise ValueError("unverified scanner Java LTS resolver declaration")
    return True


def without_resolver(jobs, expected):
    matches = [j for j in jobs if isinstance(j, dict) and j.get("name") == RESOLVER_JOB]
    if len(matches) != int(expected):
        raise ValueError("missing, duplicate or unexpected scanner Java LTS resolver job")
    if matches and (matches[0].get("status") != "completed"
                    or matches[0].get("conclusion") != "success"):
        raise ValueError("scanner Java LTS resolver did not complete successfully")
    return [j for j in jobs if j not in matches]
