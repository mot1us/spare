#!/usr/bin/env python3
"""Generate SportsWorldTeams.kt: public ESPN team names/IDs for the leagues added in 0.61.0.

Developer tool only: the app never makes these requests. Usage:
  python3 scripts/sports_world_teams.py
It rewrites app/src/main/java/io/github/mot1us/spare/SportsWorldTeams.kt, and adds the new competitions to soccer
teams SportsExtraTeams.kt already lists (a club in the Champions League and La Liga is one team).
"""
import json
import re
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "app/src/main/java/io/github/mot1us/spare"
# Spare league id -> ESPN path. Keep in step with SportsLeagues.all.
LEAGUES = {
    "LALIGA": "soccer/esp.1", "SERIEA": "soccer/ita.1", "BUND": "soccer/ger.1", "LIGUE1": "soccer/fra.1",
    "LIGAMX": "soccer/mex.1", "UEL": "soccer/uefa.europa", "EFL": "soccer/eng.2", "NWSL": "soccer/usa.nwsl",
    "WNBA": "basketball/wnba", "PWHL": "hockey/pwhl", "CFL": "football/cfl", "UFL": "football/ufl",
    "AFL": "australian-football/afl",
}
LIMIT = 8 * 1024 * 1024


def fetch(item):
    league, path = item
    url = f"https://site.api.espn.com/apis/site/v2/sports/{path}/teams?limit=1000"
    with urlopen(Request(url, headers={"User-Agent": "Spare-team-audit"}), timeout=20) as response:
        raw = response.read(LIMIT + 1)
    assert len(raw) <= LIMIT, f"{league}: response too large"
    return league, [entry["team"] for entry in json.loads(raw)["sports"][0]["leagues"][0]["teams"]]


def kotlin(value):
    return '"' + value.replace("\\", "\\\\").replace('"', '\\"').replace("$", "\\$") + '"'


def logo(team):
    for item in team.get("logos") or []:
        href = str(item.get("href", ""))
        if re.fullmatch(r"https://a\.espncdn\.com/[A-Za-z0-9/._-]+\.png", href):
            return href
    return ""


def main():
    with ThreadPoolExecutor(max_workers=4) as pool:
        directory = dict(pool.map(fetch, LEAGUES.items()))
    extra_path = SOURCE / "SportsExtraTeams.kt"
    extra = extra_path.read_text()
    known_soccer = set(re.findall(r'SportsTeam\("soccer:(\d+)"', extra))
    soccer, rows, added = {}, [], {}
    for league, teams in directory.items():
        for team in teams:
            name = str(team.get("displayName", "")).strip()
            code = str(team.get("abbreviation", "")).strip()
            api_id = str(team.get("id", "")).strip()
            if not name or not api_id.isdigit():
                continue
            soccer_team = LEAGUES[league].startswith("soccer/")
            # A city alone ("Boston") would match other teams' channels; clubs keep their short name, as the existing
            # soccer teams do, and other leagues use code, full name and nickname, as the NBA and NHL teams do.
            short = str(team.get("shortDisplayName", "")).strip() if soccer_team else ""
            nickname = str(team.get("name", "")).strip() if not soccer_team else ""
            aliases = sorted({value for value in (code, name, short, nickname) if len(value) >= 2})
            if LEAGUES[league].startswith("soccer/"):
                if api_id in known_soccer:
                    added.setdefault(api_id, set()).add(league)
                    continue
                entry = soccer.setdefault(api_id, {"name": name, "aliases": set(aliases), "leagues": set(), "logo": logo(team)})
                entry["aliases"].update(aliases); entry["leagues"].add(league)
            elif re.fullmatch(r"[A-Z0-9]{2,5}", code):
                rows.append(f'        SportsTeam({kotlin(league.lower() + ":" + code)}, {kotlin(league)}, {kotlin(name)}, listOf({", ".join(map(kotlin, aliases))}), '
                            f'{kotlin(api_id)}, setOf({kotlin(league)}), {kotlin(logo(team))}),')
    for api_id, entry in sorted(soccer.items(), key=lambda item: item[1]["name"]):
        leagues = ", ".join(map(kotlin, sorted(entry["leagues"])))
        rows.append(f'        SportsTeam({kotlin("soccer:" + api_id)}, "Soccer", {kotlin(entry["name"])}, listOf({", ".join(map(kotlin, sorted(entry["aliases"])))}), '
                    f'{kotlin(api_id)}, setOf({leagues}), {kotlin(entry["logo"] or f"https://a.espncdn.com/i/teamlogos/soccer/500/{api_id}.png")}),')
    (SOURCE / "SportsWorldTeams.kt").write_text(
        "package io.github.mot1us.spare\n\n"
        "/** Public ESPN team names/IDs for the leagues added in 0.61.0 (scripts/sports_world_teams.py). No playback data. */\n"
        "internal object SportsWorldTeams {\n    val teams = listOf(\n" + "\n".join(rows) + "\n    )\n}\n")
    # Clubs already listed for the Champions League or the Premier League also play in the new competitions.
    def widen(match):
        leagues = set(re.findall(r'"([A-Z0-9]+)"', match.group(3))) | added.get(match.group(2), set())
        return match.group(1) + "setOf(" + ", ".join(map(kotlin, sorted(leagues))) + ")"
    extra_path.write_text(re.sub(r'(SportsTeam\("soccer:(\d+)",[^\n]*?)setOf\(([^)]*)\)', widen, extra))
    print(", ".join(f"{league} {len(teams)}" for league, teams in directory.items()), f"· {len(rows)} new teams, {len(added)} clubs widened")


if __name__ == "__main__":
    main()
