# Nova Transit

A small web app that shows when the next train, trolley, and bus leave from Villanova University, using SEPTA's public data.

Grace Johnson, December 2026

Final project for CSC 2405 Distributed Systems, Villanova University

## What it does

SEPTA's schedules cover the whole region, but a Villanova student usually needs just three things: Regional Rail (Paoli/Thorndale) at Villanova station, the Norristown High Speed Line at Villanova, and the Route 105 bus on Lancaster Ave. Nova Transit puts those on one page, with the soonest departure at the top and a card for each service.

Each departure is tagged Live or Scheduled so it's clear which one you're looking at. Regional Rail is live while trains are running and falls back to the timetable overnight. The Norristown line is timetable only, because SEPTA doesn't publish live positions for it.

## How it works

Docker Compose starts three containers:

- **poller**: a Java program that asks SEPTA for fresh data every 30 seconds and saves it to the database.
- **database**: PostgreSQL. It holds the latest departures and a record of when each source last updated successfully.
- **api**: a Java HTTP server that reads from the database and serves the web page and a JSON endpoint.

The API never calls SEPTA itself. If SEPTA is slow or down, the poller leaves the last good data in place instead of wiping it, and the page shows a warning with the time of the last successful update. Each refresh replaces a source's rows in one transaction, so the page never sees half-old, half-new data.

## Running it

You need Docker Desktop.

```
git clone <this repo's URL>
cd nova-transit
docker compose up --build
```

Then open http://localhost:8085. The first build takes a minute or two while Maven downloads dependencies.

Other URLs: `/health` for a quick check and `/api/departures` for the raw JSON.

To stop, press Ctrl+C and run `docker compose down`. Add `-v` to also delete the database. The tables are created from `db/init.sql` the first time the database starts, so if you change that file, run `docker compose down -v` first.

## Data

All data comes from SEPTA's public API at www3.septa.org/api, which needs no key:

- `Arrivals` for live Regional Rail trains at Villanova station
- `BusSchedules` for timetables (Norristown line, Route 105, and Regional Rail overnight)
- `TransitView` for live Route 105 bus positions

The stops are hard-coded in `PollerMain.java`: Villanova rail station (90514), the two Norristown line stops (1929 and 32193), and the two Lancaster Av and Villanova University bus stops (19343 and 19425).

## Limitations

- It only covers Villanova. Changing the stop IDs would point it somewhere else.
- Live bus delays depend on trip IDs in SEPTA's live feed matching the ones in its timetable. I couldn't confirm that they always do, and until a bus matches, the card shows the timetable.
- Overnight, Regional Rail shows only the few timetable trips SEPTA returns for the day.
- The database password in `compose.yaml` is a placeholder for local use.

## Built with

Java 21 with the built-in HTTP server and Jackson, PostgreSQL 16, Docker Compose, and plain HTML, CSS, and JavaScript.
