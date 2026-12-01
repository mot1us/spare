#!/usr/bin/env python3
"""Generate SportsWorldTeams.kt: public ESPN team names/IDs for the leagues added in 0.61.0 and 0.63.0.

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
    # 0.63.0 (issue #9's list): rugby union, rugby league, more soccer and the NBL.
    "SIXN": "rugby/180659", "PREMR": "rugby/267979", "TOP14": "rugby/270559", "SUPERR": "rugby/242041", "URC": "rugby/270557",
    "CHAMPCUP": "rugby/271937", "RCHAMP": "rugby/244293", "RWC": "rugby/164205", "NRL": "rugby-league/3",
    "ERED": "soccer/ned.1", "PRIM": "soccer/por.1", "SUPERLIG": "soccer/tur.1", "SAUDI": "soccer/ksa.1", "BRASIL": "soccer/bra.1",
    "ARGLPF": "soccer/arg.1", "ALEAGUE": "soccer/aus.1", "FACUP": "soccer/eng.fa", "NBL": "basketball/nbl",
}
# Leagues added after 0.61.0: their aliases never repeat a name another team already uses ("Kings", "Phoenix",
# "Leicester"), so a listing for one sport cannot be read as a game in another.
GUARDED = {"SIXN", "PREMR", "TOP14", "SUPERR", "URC", "CHAMPCUP", "RCHAMP", "RWC", "NRL", "ERED", "PRIM", "SUPERLIG", "SAUDI",
           "BRASIL", "ARGLPF", "ALEAGUE", "FACUP", "NBL"}


# ESPN names NRL clubs by nickname alone; listings and fans use the full name.
NRL_PLACES = {"Broncos": "Brisbane", "Bulldogs": "Canterbury-Bankstown", "Cowboys": "North Queensland", "Dragons": "St George Illawarra",
              "Eels": "Parramatta", "Knights": "Newcastle", "Panthers": "Penrith", "Rabbitohs": "South Sydney", "Raiders": "Canberra",
              "Roosters": "Sydney", "Sea Eagles": "Manly Warringah", "Sharks": "Cronulla-Sutherland", "Storm": "Melbourne",
              "Titans": "Gold Coast", "Warriors": "New Zealand"}


def taken_names():
    """Every name and alias the hand-kept and college team lists already use, lowercased."""
    names = set()
    strings = re.compile(r'"([^"]*)"')
    for file in ("SportsCatalog.kt", "SportsExtraTeams.kt"):
        text = (SOURCE / file).read_text()
        # SportsTeam("id", "League", "Name", listOf("alias", ...), ...) and team("League", "CODE", "Name", "alias", ...)
        for match in re.finditer(r'SportsTeam\("[^"]*",\s*"[^"]*",\s*"([^"]*)",\s*listOf\(([^)]*)\)', text):
            names.add(match.group(1).lower()); names.update(value.lower() for value in strings.findall(match.group(2)))
            # The city too ("Phoenix" of the Phoenix Suns): a listing names a team by its city.
            names.add(" ".join(match.group(1).split()[:-1]).lower())
            # And its last word ("United", "Wildcats"): a bare nickname shared with another team says too little.
            names.add(match.group(1).split()[-1].lower() if match.group(1).split() else "")
        for match in re.finditer(r'\bteam\(([^)]*)\)', text):
            names.update(value.lower() for value in strings.findall(match.group(1))[2:])
    for row in (SOURCE / "SportsCollegeTeams.kt").read_text().splitlines():
        fields = row.split("\t")
        if len(fields) >= 3 and fields[0].isdigit():
            names.update(value.lower() for value in [fields[1]] + fields[2].split("|"))
            names.add(fields[1].split()[-1].lower() if fields[1].split() else "")
    return names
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
    taken = taken_names()
    soccer, rugby, rows, added = {}, {}, [], {}
    for league, teams in directory.items():
        for team in teams:
            name = str(team.get("displayName", "")).strip()
            location = str(team.get("location", "")).strip()
            nick = name
            if league == "NRL" and name in NRL_PLACES:
                name = f"{NRL_PLACES[name]} {name}"
            # NRL lists nicknames only ("Broncos"): the card says "Brisbane Broncos".
            if league in GUARDED and " " not in name and location and location.lower() not in name.lower():
                name = f"{location} {name}"
            code = str(team.get("abbreviation", "")).strip()
            api_id = str(team.get("id", "")).strip()
            if not name or not api_id.isdigit():
                continue
            soccer_team = LEAGUES[league].startswith("soccer/")
            rugby_team = LEAGUES[league].startswith("rugby/")
            # A city alone ("Boston") would match other teams' channels; clubs keep their short name, as the existing
            # soccer teams do, and other leagues use code, full name and nickname, as the NBA and NHL teams do.
            short = str(team.get("shortDisplayName", "")).strip() if soccer_team or rugby_team else ""
            nickname = str(team.get("name", "")).strip() if not (soccer_team or rugby_team) else ""
            aliases = sorted({value for value in (code, name, short, nickname) if len(value) >= 2})
            if league == "NRL":
                aliases = sorted(set(aliases) | {nick})
            if league in GUARDED:
                aliases = [value for value in aliases if value == name or value.lower() not in taken]
            if rugby_team:
                # One national side or club across competitions (Ireland in the Six Nations and the World Cup).
                entry = rugby.setdefault(api_id, {"name": name, "aliases": set(aliases), "leagues": set(), "logo": logo(team)})
                entry["aliases"].update(aliases); entry["leagues"].add(league)
                continue
            if LEAGUES[league].startswith("soccer/"):
                if api_id in known_soccer:
                    added.setdefault(api_id, set()).add(league)
                    continue
                entry = soccer.setdefault(api_id, {"name": name, "aliases": set(aliases), "leagues": set(), "logo": logo(team)})
                entry["aliases"].update(aliases); entry["leagues"].add(league)
            elif league in GUARDED or re.fullmatch(r"[A-Z0-9]{2,5}", code):
                # Newer leagues are keyed by ESPN's number: NRL codes repeat (Canterbury and Canberra are both "CAN").
                key = league.lower() + ":" + (api_id if league in GUARDED else code)
                rows.append(f'        SportsTeam({kotlin(key)}, {kotlin(league)}, {kotlin(name)}, listOf({", ".join(map(kotlin, aliases))}), '
                            f'{kotlin(api_id)}, setOf({kotlin(league)}), {kotlin(logo(team))}),')
    for api_id, entry in sorted(rugby.items(), key=lambda item: item[1]["name"]):
        leagues = ", ".join(map(kotlin, sorted(entry["leagues"])))
        rows.append(f'        SportsTeam({kotlin("rugby:" + api_id)}, "Rugby", {kotlin(entry["name"])}, listOf({", ".join(map(kotlin, sorted(entry["aliases"])))}), '
                    f'{kotlin(api_id)}, setOf({leagues}), {kotlin(entry["logo"])}),')
    for api_id, entry in sorted(soccer.items(), key=lambda item: item[1]["name"]):
        leagues = ", ".join(map(kotlin, sorted(entry["leagues"])))
        rows.append(f'        SportsTeam({kotlin("soccer:" + api_id)}, "Soccer", {kotlin(entry["name"])}, listOf({", ".join(map(kotlin, sorted(entry["aliases"])))}), '
                    f'{kotlin(api_id)}, setOf({leagues}), {kotlin(entry["logo"] or f"https://a.espncdn.com/i/teamlogos/soccer/500/{api_id}.png")}),')
    (SOURCE / "SportsWorldTeams.kt").write_text(
        "package io.github.mot1us.spare\n\n"
        "/** Public ESPN team names/IDs for the leagues added in 0.61.0 and 0.63.0 (scripts/sports_world_teams.py). No playback data. */\n"
        "internal object SportsWorldTeams {\n    val teams = listOf(\n" + "\n".join(rows) + "\n    )\n}\n")
    # Clubs already listed for the Champions League or the Premier League also play in the new competitions.
    def widen(match):
        leagues = set(re.findall(r'"([A-Z0-9]+)"', match.group(3))) | added.get(match.group(2), set())
        return match.group(1) + "setOf(" + ", ".join(map(kotlin, sorted(leagues))) + ")"
    extra_path.write_text(re.sub(r'(SportsTeam\("soccer:(\d+)",[^\n]*?)setOf\(([^)]*)\)', widen, extra))
    print(", ".join(f"{league} {len(teams)}" for league, teams in directory.items()), f"· {len(rows)} new teams, {len(added)} clubs widened")


if __name__ == "__main__":
    main()
