# tools

## make_track_detail.py

Builds the app's detailed track layer from the Network Rail "NWR Track Model" shapefiles.

    python make_track_detail.py "C:\path\to\shapefiles"

Needs `NWR_TrackCentreLines`, `NWR_Waymarks` and `NWR_TrackNodes` (.shp and .dbf) in the
given directory, and writes three assets into `app/src/main/assets`:

| asset | contents |
|---|---|
| `trackdetail_gb.bin` | every individual track, simplified to 0.4 m, quarter-metre deltas |
| `mileageposts_gb.bin` | mileage posts: position, mileage value, miles or chains |
| `tracknodes_gb.bin` | pointwork: position and valency |

Geometry stays in British National Grid, which is what the app's line data already uses;
measured against those lines the residual is under 3 m, so no transform is applied.

The output is deterministic: the same release produces byte-identical assets.

## kml2gpx

Unrelated: converts KML recordings to GPX. See `kml2gpx/README.txt`.