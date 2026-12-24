-- The OS's error estimates for a fix's altitude, speed and bearing (ADR 0031). Forward-only and
-- additive: points stored before this migration read them as null, because they were never sent.
-- Units as everywhere: metres, metres per second, degrees.
ALTER TABLE raw_points
    ADD COLUMN vertical_accuracy double precision,
    ADD COLUMN speed_accuracy    double precision,
    ADD COLUMN bearing_accuracy  double precision;
