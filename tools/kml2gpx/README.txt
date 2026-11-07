KML to GPX - Railway Toolkit
============================

Converts recordings from Geo Tracker (or anything else that writes a KML with a gx:Track)
into the GPX and CSV that Railway Toolkit produces, with the same naming, the same place
rules and the same file layout.

Using it
--------

Double-click  "KML to GPX.cmd".

  1. Add KML files...   choose as many as you like (Ctrl or Shift to select)
     Add a folder...    pulls in every .kml underneath it
  2. Output folder      where the GPX and CSV are written
  3. Shortest stand     stops shorter than this are ignored (default 60 seconds)
  4. Convert

Each recording becomes two files, named as the app names them:

  20261029 2230 - Oxenholme Lake District to Blackpool North - 1Q30 - 43272 + 43277.gpx
  20261029 2230 - Oxenholme Lake District to Blackpool North - 1Q30 - 43272 + 43277.csv

Existing files are never overwritten; a repeat conversion gets " (2)" appended.

What it reads out of the KML
----------------------------

  * the route, headcode and locomotives, from the description line
    ("Oxenholme Lake District to Blackpool North - 1Q30 - 43272 + 43277")
  * every track point, with a speed worked out over a five second window, as the app does

Marks, using the app's own rules
--------------------------------

  * stations   entered within 200 m, re-armed beyond 450 m; one marker a station with
               every pass listed. A station where the train stood is recorded as a stop
               instead, so it is not also called a pass
  * junctions  within 75 m of the line between fixes, re-armed beyond 300 m; one marker a
               junction, every pass listed
  * stops      Geo Tracker stops logging while standing, so its gaps are the stands.
               Gaps of 90 seconds or more are taken as a stop, joined up when one stand
               produced several, and named for the nearest station (within 200 m), junction
               (600 m) or town (2.5 km), numbered per visit: "Preston (Lancs) (1)"

Command line, if you want to script it
--------------------------------------

  powershell -NoProfile -ExecutionPolicy Bypass -File KmlToGpx.ps1 ^
      -Cli -Folder "D:\KML" -OutDir "D:\GPX" [-IntoSubfolder] [-MinStandSeconds 120]

  Exit code 0 means every file converted.

Files
-----

  KmlToGpx.ps1     the program (PowerShell driving compiled C#, no installation needed)
  KML to GPX.cmd   double-click launcher
  data\            the app's line, station, junction and place data

  data\stations_latlon.txt is a cache of station grid references converted to lat/lon.
  Delete it and it is rebuilt on the next run (a few seconds).
