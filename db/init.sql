CREATE TABLE IF NOT EXISTS departures (
                                          id             SERIAL PRIMARY KEY,
                                          source         TEXT NOT NULL,         -- 'rail', 'bus', or 'nhsl'
                                          stop_label     TEXT NOT NULL,         -- eg, 'Villanova Station'
                                          direction      TEXT NOT NULL,         -- eg, 'Northbound'
                                          trip_id        TEXT NOT NULL,
                                          destination    TEXT,
                                          scheduled_time TIMESTAMPTZ NOT NULL,
                                          delay_minutes  INTEGER,               -- NULL when there's no live data
                                          is_live        BOOLEAN NOT NULL DEFAULT FALSE,
                                          fetched_at     TIMESTAMPTZ NOT NULL DEFAULT now()
    );

CREATE TABLE IF NOT EXISTS source_status (
                                             source          TEXT PRIMARY KEY,
                                             last_success_at TIMESTAMPTZ,
                                             last_attempt_at TIMESTAMPTZ,
                                             last_error      TEXT
);

INSERT INTO source_status (source)
VALUES ('rail'), ('bus'), ('nhsl')
    ON CONFLICT DO NOTHING;