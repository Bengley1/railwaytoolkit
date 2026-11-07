param(
    [string[]]$Files,
    [string]$Folder,
    [string]$OutDir,
    [switch]$IntoSubfolder,
    [int]$MinStandSeconds = 60,
    [switch]$Cli
)

$ErrorActionPreference = 'Stop'
if ($PSScriptRoot) { Set-Location -LiteralPath $PSScriptRoot }
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

$source = @'
using System;
using System.Collections.Generic;
using System.Drawing;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text;
using System.Text.RegularExpressions;
using System.Windows.Forms;
using System.Xml.Linq;

namespace KmlConverter
{
    // ---------------------------------------------------------------- geometry
    static class Proj
    {
        const double RAD = Math.PI / 180.0;

        /// <summary>The app's GB grid, ported from Projection.java.</summary>
        public static void GbGrid(double lon, double lat, out double east, out double north)
        {
            const double e2 = 0.006694380066764841;
            const double aa = 6375593.856276823;
            const double b = 6354217.696956318;
            double phi0 = 49.0 * RAD;
            double lam0 = -2.0 * RAD;

            double phi = lat * RAD, lam = lon * RAD;
            double sinP = Math.Sin(phi), cosP = Math.Cos(phi), tanP = Math.Tan(phi);
            double d6 = 1.0 - (sinP * sinP) * e2;
            double nu = aa / Math.Sqrt(d6);
            double nuRho = nu / ((0.9933056199332352 * nu) / d6);
            double d8 = nuRho - 1.0;

            double dLam = lam - lam0;
            double c2 = cosP * cosP, c3 = c2 * cosP, c5 = c3 * c2 * cosP;
            double t2 = tanP * tanP, d13 = 58.0 * t2;

            double eastTerm5 = (((14.0 * d8) + ((t2 * tanP * tanP) + (5.0 - 18.0 * t2))) - (d13 * d8))
                * c5 * (nu / 120.0);

            double lam3 = dLam * dLam * dLam;
            east = eastTerm5 * lam3 * dLam * dLam
                + ((nuRho - t2) * (nu / 6.0) * c3 * lam3)
                + (nu * cosP * dLam) + 400000.0;

            double lam4 = lam3 * dLam, lam6 = lam4 * dLam * dLam;
            double dp = phi - phi0, ds = phi + phi0;

            double a1 = lam6 * ((t2 * t2) + (61.0 - d13)) * c2 * c2 * cosP * (nu / 720.0) * sinP;
            double a2 = lam4 * ((d8 * 9.0) + (5.0 - t2)) * (nu / 24.0) * sinP * c3;
            double a3 = (dLam * dLam) * (nu / 2.0) * sinP * cosP;

            double mer = (1.0016827510509247 * dp) - (Math.Cos(ds) * (Math.Sin(dp) * 0.005046132989982788));
            mer += Math.Cos(2 * ds) * (Math.Sin(2 * dp) * 5.295967884178989e-6);
            mer -= Math.Cos(3 * ds) * (Math.Sin(3 * dp) * 6.905258035595049e-9);

            north = a1 + a2 + a3 + (mer * b) - 100000.0;
        }

        public static bool GridToLatLon(double x, double y, out double lon, out double lat)
        {
            lon = -2.0; lat = 53.0;
            for (int i = 0; i < 40; i++)
            {
                double gx, gy;
                GbGrid(lon, lat, out gx, out gy);
                double ex = gx - x, ey = gy - y;
                if (Math.Abs(ex) < 0.05 && Math.Abs(ey) < 0.05) break;

                const double h = 1e-5;
                double ax, ay, bx, by;
                GbGrid(lon + h, lat, out ax, out ay);
                GbGrid(lon, lat + h, out bx, out by);
                double j11 = (ax - gx) / h, j21 = (ay - gy) / h;
                double j12 = (bx - gx) / h, j22 = (by - gy) / h;
                double det = j11 * j22 - j12 * j21;
                if (Math.Abs(det) < 1e-12) return false;

                double dLon = (ex * j22 - ey * j12) / det;
                double dLat = (j11 * ey - j21 * ex) / det;
                lon -= Math.Max(-1.0, Math.Min(1.0, dLon));
                lat -= Math.Max(-1.0, Math.Min(1.0, dLat));
            }
            return true;
        }

        public static double Metres(double a, double b, double c, double d)
        {
            return Math.Sqrt(Math.Pow((c - a) * 111320, 2)
                + Math.Pow((d - b) * 111320 * Math.Cos(a * RAD), 2));
        }

        public static double SegMetres(double px, double py, double ax, double ay,
                                       double bx, double by)
        {
            double k = Math.Cos(ax * RAD);
            double axm = ax * 111320, aym = ay * 111320 * k;
            double bxm = bx * 111320, bym = by * 111320 * k;
            double pxm = px * 111320, pym = py * 111320 * k;
            double dx = bxm - axm, dy = bym - aym;
            double l2 = dx * dx + dy * dy;
            if (l2 <= 1e-9) return Math.Sqrt(Math.Pow(pxm - axm, 2) + Math.Pow(pym - aym, 2));
            double t = ((pxm - axm) * dx + (pym - aym) * dy) / l2;
            t = Math.Max(0, Math.Min(1, t));
            return Math.Sqrt(Math.Pow(pxm - (axm + t * dx), 2) + Math.Pow(pym - (aym + t * dy), 2));
        }
    }

    // ---------------------------------------------------------------- data
    class Station { public string Name; public double Lat, Lon; }
    class Junction { public string Name; public double Lat, Lon; }
    class Town { public string Name; public double Lat, Lon; }

    class DataSet
    {
        public readonly List<Station> Stations = new List<Station>();
        public readonly List<Junction> Junctions = new List<Junction>();
        public readonly List<Town> Towns = new List<Town>();

        public static DataSet Load(string dataDir)
        {
            var d = new DataSet();

            string cache = Path.Combine(dataDir, "stations_latlon.txt");
            if (File.Exists(cache))
            {
                foreach (var line in File.ReadAllLines(cache, Encoding.UTF8))
                {
                    var f = line.Split('\t');
                    if (f.Length < 3) continue;
                    double lat, lon;
                    if (!double.TryParse(f[1], NumberStyles.Float, CultureInfo.InvariantCulture, out lat)) continue;
                    if (!double.TryParse(f[2], NumberStyles.Float, CultureInfo.InvariantCulture, out lon)) continue;
                    d.Stations.Add(new Station { Name = f[0], Lat = lat, Lon = lon });
                }
            }
            else
            {
                var rows = new List<string>();
                foreach (var line in File.ReadAllLines(Path.Combine(dataDir, "waypoints_gb.txt"), Encoding.GetEncoding("ISO-8859-1")))
                {
                    var f = line.Split('\t');
                    if (f.Length < 6 || f[5] != "G01") continue;
                    double gx, gy;
                    if (!double.TryParse(f[3], NumberStyles.Float, CultureInfo.InvariantCulture, out gx)) continue;
                    if (!double.TryParse(f[4], NumberStyles.Float, CultureInfo.InvariantCulture, out gy)) continue;
                    double lat, lon;
                    if (!Proj.GridToLatLon(gx, gy, out lon, out lat)) continue;
                    string name = Regex.Replace(f[2], @"\s*\[[A-Z0-9]+\]\s*$", "").Trim();
                    d.Stations.Add(new Station { Name = name, Lat = lat, Lon = lon });
                    rows.Add(string.Format(CultureInfo.InvariantCulture, "{0}\t{1:F7}\t{2:F7}", name, lat, lon));
                }
                File.WriteAllLines(cache, rows, Encoding.UTF8);
            }

            foreach (var line in File.ReadAllLines(Path.Combine(dataDir, "features_gb.txt"), Encoding.GetEncoding("ISO-8859-1")))
            {
                if (!line.StartsWith("J\t")) continue;
                var f = line.Split('\t');
                if (f.Length < 4) continue;
                double lat, lon;
                if (!double.TryParse(f[2], NumberStyles.Float, CultureInfo.InvariantCulture, out lat)) continue;
                if (!double.TryParse(f[3], NumberStyles.Float, CultureInfo.InvariantCulture, out lon)) continue;
                bool dupe = d.Junctions.Any(j => string.Equals(j.Name, f[1], StringComparison.OrdinalIgnoreCase)
                    && Proj.Metres(j.Lat, j.Lon, lat, lon) < 400);
                if (!dupe) d.Junctions.Add(new Junction { Name = f[1], Lat = lat, Lon = lon });
            }

            foreach (var line in File.ReadAllLines(Path.Combine(dataDir, "places_gb.txt"), Encoding.GetEncoding("ISO-8859-1")))
            {
                if (line.StartsWith("#")) continue;
                var f = line.Split('\t');
                if (f.Length < 4) continue;
                double lat, lon;
                if (!double.TryParse(f[2], NumberStyles.Float, CultureInfo.InvariantCulture, out lat)) continue;
                if (!double.TryParse(f[3], NumberStyles.Float, CultureInfo.InvariantCulture, out lon)) continue;
                d.Towns.Add(new Town { Name = f[1], Lat = lat, Lon = lon });
            }
            return d;
        }
    }

    // ---------------------------------------------------------------- conversion
    class Fix { public double Lat, Lon, Speed; public DateTime When; }
    class Mark
    {
        public string Kind, Name;
        public double Lat, Lon;
        public List<DateTime> Times = new List<DateTime>();
        public DateTime Arrive, Depart;
    }

    class Result
    {
        public string Gpx, Csv, Name;
        public int Points, Stations, Junctions, Stops;
        public double Km, MaxMps;
    }

    static class Converter
    {
        const double STATION_IN = 200, STATION_OUT = 450;
        const double JUNCTION_IN = 75, JUNCTION_OUT = 300;
        const double JUNCTION_NAMING = 600, PLACE_NAMING = 2500;
        const double SPEED_WINDOW_S = 5.0;

        static readonly CultureInfo Inv = CultureInfo.InvariantCulture;

        public static Result Convert(string kmlPath, DataSet data, string outDir,
                                     bool intoSubfolder, int minStandSeconds, Action<string> log)
        {
            var doc = XDocument.Load(kmlPath);
            XNamespace kml = "http://www.opengis.net/kml/2.2";
            XNamespace gx = "http://www.google.com/kml/ext/2.2";

            var root = doc.Root.Element(kml + "Document") ?? doc.Root;

            string title = (string)(root.Element(kml + "name") ?? new XElement("n")) ?? "";
            string desc = (string)(root.Element(kml + "description") ?? new XElement("d")) ?? "";
            log(string.Format("  name: {0}", title));
            if (!string.IsNullOrWhiteSpace(desc)) log(string.Format("  description: {0}", desc));

            // route / headcode / traction out of the description
            string route = desc, headcode = "", loco1 = "", loco2 = "";
            var m = Regex.Match(desc, @"^(.+?)\s+-\s+(\S+)\s+-\s+(.+)$");
            if (m.Success)
            {
                route = m.Groups[1].Value.Trim();
                headcode = m.Groups[2].Value.Trim();
                var traction = m.Groups[3].Value.Trim();
                var parts = traction.Split('+').Select(x => x.Trim()).Where(x => x.Length > 0).ToList();
                loco1 = parts.Count > 0 ? parts[0] : "";
                loco2 = parts.Count > 1 ? parts[1] : "";
            }
            string startName = route, endName = "";
            var to = Regex.Match(route, @"^(.+?)\s+to\s+(.+)$");
            if (to.Success) { startName = to.Groups[1].Value.Trim(); endName = to.Groups[2].Value.Trim(); }

            // the track
            var fixes = new List<Fix>();
            foreach (var track in root.Descendants(gx + "Track"))
            {
                // Only <gx:coord> carries the gx prefix - <when> sits in the KML namespace,
                // so match on the local name rather than the qualified one.
                var whens = track.Elements()
                    .Where(e => e.Name.LocalName == "when")
                    .Select(e => DateTime.Parse(e.Value, Inv,
                        DateTimeStyles.AdjustToUniversal | DateTimeStyles.AssumeUniversal))
                    .ToList();
                var coords = track.Elements()
                    .Where(e => e.Name.LocalName == "coord")
                    .Select(e => Regex.Split(e.Value.Trim(), @"\s+"))
                    .ToList();
                int n = Math.Min(whens.Count, coords.Count);
                for (int i = 0; i < n; i++)
                {
                    double lon, lat;
                    if (!double.TryParse(coords[i][0], NumberStyles.Float, Inv, out lon)) continue;
                    if (!double.TryParse(coords[i][1], NumberStyles.Float, Inv, out lat)) continue;
                    fixes.Add(new Fix { Lat = lat, Lon = lon, When = whens[i] });
                }
            }
            if (fixes.Count < 10) throw new Exception("no usable track points");

            // a Geo Tracker track can also be a plain LineString with no times
            fixes.Sort((a, b) => a.When.CompareTo(b.When));

            double km = 0;
            for (int i = 1; i < fixes.Count; i++)
                km += Proj.Metres(fixes[i - 1].Lat, fixes[i - 1].Lon, fixes[i].Lat, fixes[i].Lon) / 1000.0;

            // speed over a five second window, as the app records it
            for (int i = 0; i < fixes.Count; i++)
            {
                int lo = i, hi = i;
                while (lo > 0 && (fixes[i].When - fixes[lo - 1].When).TotalSeconds <= SPEED_WINDOW_S) lo--;
                while (hi < fixes.Count - 1 && (fixes[hi + 1].When - fixes[i].When).TotalSeconds <= SPEED_WINDOW_S) hi++;
                double dt = (fixes[hi].When - fixes[lo].When).TotalSeconds;
                double d = 0;
                for (int k = lo; k < hi; k++)
                {
                    double seg = Proj.Metres(fixes[k].Lat, fixes[k].Lon,
                                             fixes[k + 1].Lat, fixes[k + 1].Lon);
                    double sdt = (fixes[k + 1].When - fixes[k].When).TotalSeconds;
                    // a fix that jumps is not a train doing 400 mph
                    if (seg > 250 || (sdt > 0 && seg / sdt > 90)) continue;
                    d += seg;
                }
                fixes[i].Speed = dt > 0 ? Math.Min(d / dt, 90.0) : 0.0;
            }

            // stops: Geo Tracker stops logging while standing, so the gaps are the stands
            var raw = new List<Mark>();
            for (int i = 1; i < fixes.Count; i++)
            {
                double gap = (fixes[i].When - fixes[i - 1].When).TotalSeconds;
                if (gap < 90) continue;
                raw.Add(new Mark
                {
                    Kind = "stop", Lat = fixes[i - 1].Lat, Lon = fixes[i - 1].Lon,
                    Arrive = fixes[i - 1].When, Depart = fixes[i].When
                });
            }
            var stops = new List<Mark>();
            foreach (var s in raw)
            {
                if (stops.Count > 0)
                {
                    var last = stops[stops.Count - 1];
                    if ((s.Arrive - last.Depart).TotalSeconds <= 180
                        && Proj.Metres(last.Lat, last.Lon, s.Lat, s.Lon) <= 300)
                    {
                        if (s.Depart > last.Depart) last.Depart = s.Depart;
                        continue;
                    }
                }
                stops.Add(s);
            }
            stops = stops.Where(s => (s.Depart - s.Arrive).TotalSeconds >= minStandSeconds).ToList();

            // a slow crawl that never produced a gap is still a stand
            int stopStart = -1;
            for (int i = 0; i < fixes.Count; i++)
            {
                bool slow = fixes[i].Speed <= 1.5;
                if (slow && stopStart < 0) stopStart = i;
                else if (!slow && stopStart >= 0)
                {
                    if ((fixes[i].When - fixes[stopStart].When).TotalSeconds > 45)
                    {
                        bool overlap = stops.Any(s =>
                            Math.Abs((s.Arrive - fixes[stopStart].When).TotalSeconds) < 900);
                        if (!overlap)
                            stops.Add(new Mark
                            {
                                Kind = "stop", Lat = fixes[stopStart].Lat, Lon = fixes[stopStart].Lon,
                                Arrive = fixes[stopStart].When, Depart = fixes[i].When
                            });
                    }
                    stopStart = -1;
                }
            }
            stops.Sort((a, b) => a.Arrive.CompareTo(b.Arrive));

            // station visits: enter 200 m, re-arm beyond 450 m, as the app does
            var visits = new List<Mark>();
            var inside = new HashSet<string>();
            foreach (var f in fixes)
            {
                var here = new HashSet<string>();
                foreach (var st in data.Stations)
                {
                    if (Proj.Metres(f.Lat, f.Lon, st.Lat, st.Lon) > STATION_IN) continue;
                    here.Add(st.Name);
                    if (!inside.Contains(st.Name))
                    {
                        inside.Add(st.Name);
                        visits.Add(new Mark { Kind = "station", Name = st.Name, Lat = st.Lat, Lon = st.Lon });
                        visits[visits.Count - 1].Times.Add(f.When);
                    }
                }
                foreach (var nm in inside.ToList())
                {
                    var st = data.Stations.First(x => x.Name == nm);
                    if (!here.Contains(nm) && Proj.Metres(f.Lat, f.Lon, st.Lat, st.Lon) > STATION_OUT)
                        inside.Remove(nm);
                }
            }

            // name the stops, and turn the visits they interrupt into calls rather than passes
            var stopCount = new Dictionary<string, int>();
            foreach (var s in stops)
            {
                Mark hit = null;
                foreach (var v in visits)
                {
                    if (Proj.Metres(v.Lat, v.Lon, s.Lat, s.Lon) <= STATION_IN
                        && Math.Abs((v.Times[0] - s.Arrive).TotalSeconds) < 1800) { hit = v; break; }
                }
                string baseName;
                if (hit != null) { baseName = hit.Name; hit.Kind = "call"; }
                else
                {
                    string best = null; double bestD = STATION_IN;
                    foreach (var st in data.Stations)
                    {
                        double d = Proj.Metres(st.Lat, st.Lon, s.Lat, s.Lon);
                        if (d < bestD) { bestD = d; best = st.Name; }
                    }
                    if (best == null)
                    {
                        bestD = JUNCTION_NAMING;
                        foreach (var j in data.Junctions)
                        {
                            double d = Proj.Metres(j.Lat, j.Lon, s.Lat, s.Lon);
                            if (d < bestD) { bestD = d; best = j.Name; }
                        }
                    }
                    if (best == null)
                    {
                        bestD = PLACE_NAMING;
                        foreach (var t in data.Towns)
                        {
                            double d = Proj.Metres(t.Lat, t.Lon, s.Lat, s.Lon);
                            if (d < bestD) { bestD = d; best = t.Name; }
                        }
                    }
                    baseName = best ?? "Stop";
                }
                int count;
                stopCount.TryGetValue(baseName, out count);
                stopCount[baseName] = ++count;
                s.Name = string.Format("{0} ({1})", baseName, count);
            }

            // junctions: merged one marker a place, every pass listed
            var jMarks = new List<Mark>();
            var jInside = new HashSet<string>();
            Fix prev = null;
            foreach (var f in fixes)
            {
                var here = new HashSet<string>();
                foreach (var j in data.Junctions)
                {
                    double d = prev == null
                        ? Proj.Metres(f.Lat, f.Lon, j.Lat, j.Lon)
                        : Proj.SegMetres(j.Lat, j.Lon, prev.Lat, prev.Lon, f.Lat, f.Lon);
                    if (d > JUNCTION_IN) continue;
                    here.Add(j.Name);
                    if (!jInside.Contains(j.Name))
                    {
                        jInside.Add(j.Name);
                        var existing = jMarks.FirstOrDefault(x => x.Name == j.Name);
                        if (existing == null)
                        {
                            existing = new Mark { Kind = "junction", Name = j.Name, Lat = j.Lat, Lon = j.Lon };
                            jMarks.Add(existing);
                        }
                        existing.Times.Add(f.When);
                    }
                }
                foreach (var nm in jInside.ToList())
                {
                    var rec = jMarks.First(x => x.Name == nm);
                    if (!here.Contains(nm) && Proj.Metres(f.Lat, f.Lon, rec.Lat, rec.Lon) > JUNCTION_OUT)
                        jInside.Remove(nm);
                }
                prev = f;
            }

            // one station marker a station, with every pass
            var stationMarks = new List<Mark>();
            foreach (var v in visits)
            {
                if (v.Kind == "call") continue;
                var existing = stationMarks.FirstOrDefault(x => x.Name == v.Name);
                if (existing == null)
                {
                    existing = new Mark { Kind = "station", Name = v.Name, Lat = v.Lat, Lon = v.Lon };
                    stationMarks.Add(existing);
                }
                existing.Times.Add(v.Times[0]);
            }

            // ------------------------------------------------------------ write
            string fileBase = string.Format(Inv, "{0} {1} - {2} to {3} - {4} - {5} + {6}",
                fixes[0].When.ToLocalTime().ToString("yyyyMMdd"),
                fixes[0].When.ToLocalTime().ToString("HHmm"),
                startName, endName, headcode, loco1, loco2).TrimEnd(' ', '-', '+');
            fileBase = Sanitise(fileBase);

            string target = outDir;
            if (intoSubfolder) target = Path.Combine(outDir, "GPX");
            Directory.CreateDirectory(target);

            // never overwrite a conversion that is already there: a second recording of the
            // same route at the same minute would otherwise replace the first
            string unique = fileBase;
            int suffix = 1;
            while (File.Exists(Path.Combine(target, unique + ".gpx")))
            {
                suffix++;
                unique = fileBase + " (" + suffix + ")";
            }
            fileBase = unique;

            string gpxPath = Path.Combine(target, fileBase + ".gpx");
            string csvPath = Path.Combine(target, fileBase + ".csv");

            var sb = new StringBuilder();
            sb.Append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
            sb.Append("<gpx version=\"1.1\" creator=\"Railway Toolkit\"\n");
            sb.Append("     xmlns=\"http://www.topografix.com/GPX/1/1\"\n");
            sb.Append("     xmlns:rg21=\"https://rg21.co.uk/gpx/1\"\n");
            sb.Append("     xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"\n");
            sb.Append("     xsi:schemaLocation=\"http://www.topografix.com/GPX/1/1 http://www.topografix.com/GPX/1/1/gpx.xsd\">\n");
            sb.Append("  <metadata>\n");
            sb.Append("    <name>").Append(Esc(fileBase)).Append("</name>\n");
            sb.Append("    <time>").Append(Iso(fixes[0].When)).Append("</time>\n");
            sb.Append("    <desc>").Append(Esc(string.Format(Inv,
                "Headcode {0}. Locomotives {1}, {2}. Recorded {3} to {4}. {5} points. Converted from a KML recording.",
                headcode, loco1, loco2, Local(fixes[0].When), Local(fixes[fixes.Count - 1].When),
                fixes.Count))).Append("</desc>\n");
            sb.Append("    <extensions>\n");
            sb.Append("      <rg21:headcode>").Append(Esc(headcode)).Append("</rg21:headcode>\n");
            sb.Append("      <rg21:loco1>").Append(Esc(loco1)).Append("</rg21:loco1>\n");
            sb.Append("      <rg21:loco2>").Append(Esc(loco2)).Append("</rg21:loco2>\n");
            sb.Append("      <rg21:started>").Append(Local(fixes[0].When)).Append("</rg21:started>\n");
            sb.Append("      <rg21:ended>").Append(Local(fixes[fixes.Count - 1].When)).Append("</rg21:ended>\n");
            sb.Append("    </extensions>\n  </metadata>\n");

            foreach (var v in stationMarks) AppendWaypoint(sb, v);
            foreach (var v in jMarks) AppendWaypoint(sb, v);
            foreach (var s in stops) AppendWaypoint(sb, s);

            sb.Append("  <trk>\n    <name>").Append(Esc(fileBase)).Append("</name>\n    <trkseg>\n");
            foreach (var f in fixes)
            {
                sb.AppendFormat(Inv, "<trkpt lat=\"{0:F7}\" lon=\"{1:F7}\"><time>{2}</time><extensions><speed>{3:F2}</speed></extensions></trkpt>\n",
                    f.Lat, f.Lon, Iso(f.When), f.Speed);
            }
            sb.Append("    </trkseg>\n  </trk>\n</gpx>\n");
            File.WriteAllText(gpxPath, sb.ToString(), new UTF8Encoding(false));

            var csv = new StringBuilder();
            csv.AppendFormat("Recording,{0}\n", fileBase);
            csv.AppendFormat("Start,{0}\nEnd,{1}\n", Local(fixes[0].When), Local(fixes[fixes.Count - 1].When));
            csv.AppendFormat("Headcode,{0}\nLocomotive 1,{1}\nLocomotive 2,{2}\n", headcode, loco1, loco2);
            csv.AppendFormat("Start location,{0}\nEnd location,{1}\n", startName, endName);
            csv.AppendFormat("Track points,{0}\n\n", fixes.Count);
            csv.Append("Type,Name,Date,Arrive,Depart,Stopped,Latitude,Longitude\n");
            foreach (var v in stationMarks)
                csv.AppendFormat(Inv, "station,{0},{1},{2},,NO,{3:F6},{4:F6}\n", CsvCell(v.Name),
                    v.Times[0].ToLocalTime().ToString("dd/MM/yyyy"),
                    string.Join(", ", v.Times.Select(t => t.ToLocalTime().ToString("HH:mm:ss"))),
                    v.Lat, v.Lon);
            foreach (var v in jMarks)
                csv.AppendFormat(Inv, "junction,{0},{1},{2},,NO,{3:F6},{4:F6}\n", CsvCell(v.Name),
                    v.Times[0].ToLocalTime().ToString("dd/MM/yyyy"),
                    string.Join(", ", v.Times.Select(t => t.ToLocalTime().ToString("HH:mm:ss"))),
                    v.Lat, v.Lon);
            foreach (var s in stops)
                csv.AppendFormat(Inv, "stop,{0},{1},{2},{3},YES,{4:F6},{5:F6}\n", CsvCell(s.Name),
                    s.Arrive.ToLocalTime().ToString("dd/MM/yyyy"),
                    s.Arrive.ToLocalTime().ToString("HH:mm:ss"),
                    s.Depart.ToLocalTime().ToString("HH:mm:ss"), s.Lat, s.Lon);
            File.WriteAllText(csvPath, csv.ToString(), new UTF8Encoding(false));

            var res = new Result
            {
                Gpx = gpxPath, Csv = csvPath, Name = fileBase, Points = fixes.Count,
                Stations = stationMarks.Count, Junctions = jMarks.Count, Stops = stops.Count,
                Km = km, MaxMps = fixes.Max(f => f.Speed)
            };
            log(string.Format("  {0} points, {1:F0} km, max {2:F0} mph | stations {3}, junctions {4}, stops {5}",
                res.Points, res.Km, res.MaxMps * 2.2369363, res.Stations, res.Junctions, res.Stops));
            log("  wrote " + Path.GetFileName(res.Gpx));
            return res;
        }

        static void AppendWaypoint(StringBuilder sb, Mark m)
        {
            string desc;
            if (m.Kind == "stop")
                desc = string.Format("{0} \u2014 stopped, arrived {1}, departed {2}", m.Name,
                    Local(m.Arrive), Local(m.Depart));
            else if (m.Times.Count > 1)
                desc = string.Format("{0} \u2014 passed {1} times: {2}", m.Name, m.Times.Count,
                    string.Join(", ", m.Times.Select(Local)));
            else
                desc = string.Format("{0} \u2014 passed, {1}", m.Name, Local(m.Times[0]));

            var first = m.Kind == "stop" ? m.Arrive : m.Times[0];
            sb.AppendFormat(Inv, "  <wpt lat=\"{0:F7}\" lon=\"{1:F7}\">\n", m.Lat, m.Lon);
            sb.Append("    <name>").Append(Esc(m.Name)).Append("</name>\n");
            sb.Append("    <desc>").Append(Esc(desc)).Append("</desc>\n");
            sb.Append("    <time>").Append(Iso(first)).Append("</time>\n");
            sb.Append("    <sym>").Append(m.Kind == "station" ? "Railway Station"
                : m.Kind == "junction" ? "Junction" : "Flag, Blue").Append("</sym>\n");
            sb.Append("    <extensions>\n      <rg21:kind>").Append(m.Kind).Append("</rg21:kind>\n");
            sb.Append("      <rg21:arrive>").Append(Local(first)).Append("</rg21:arrive>\n");
            if (m.Kind == "stop")
                sb.Append("      <rg21:depart>").Append(Local(m.Depart)).Append("</rg21:depart>\n");
            else if (m.Times.Count > 1)
                sb.Append("      <rg21:passes>").Append(string.Join(", ", m.Times.Select(Local)))
                  .Append("</rg21:passes>\n");
            sb.Append("    </extensions>\n  </wpt>\n");
        }

        static string Sanitise(string name)
        {
            foreach (var c in Path.GetInvalidFileNameChars()) name = name.Replace(c, '-');
            return name.Trim();
        }

        static string Esc(string s)
        {
            return (s ?? "").Replace("&", "&amp;").Replace("<", "&lt;")
                .Replace(">", "&gt;").Replace("\"", "&quot;");
        }

        static string CsvCell(string s)
        {
            return s != null && s.Contains(",") ? "\"" + s.Replace("\"", "\"\"") + "\"" : s;
        }

        static string Local(DateTime t) { return t.ToLocalTime().ToString("dd/MM/yyyy HH:mm"); }
        static string Iso(DateTime t) { return t.ToString("yyyy-MM-dd'T'HH:mm:ss.fff'Z'"); }
    }

    // ---------------------------------------------------------------- ui
    class Form1 : Form
    {
        readonly ListBox files = new ListBox();
        readonly TextBox output = new TextBox();
        readonly CheckBox subfolder = new CheckBox();
        readonly NumericUpDown minStand = new NumericUpDown();
        readonly RichTextBox log = new RichTextBox();
        readonly Button convert = new Button();
        readonly ProgressBar progress = new ProgressBar();
        readonly Label summary = new Label();
        DataSet data;

        readonly string dataDir;

        public Form1(string dataDir)
        {
            this.dataDir = dataDir;
            Text = "KML to GPX - Railway Toolkit";
            Width = 860; Height = 680;
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(20, 22, 26);
            ForeColor = Color.FromArgb(237, 239, 242);
            Font = new Font("Segoe UI", 9f);

            var top = new Panel { Dock = DockStyle.Top, Height = 96, Padding = new Padding(12) };

            var addFiles = new Button { Text = "Add KML files...", Left = 12, Top = 12, Width = 150 };
            addFiles.Click += (s, e) => PickFiles();
            var addFolder = new Button { Text = "Add a folder...", Left = 170, Top = 12, Width = 140 };
            addFolder.Click += (s, e) => PickFolder();
            var clear = new Button { Text = "Clear list", Left = 318, Top = 12, Width = 100 };
            clear.Click += (s, e) => { files.Items.Clear(); };

            var outLabel = new Label { Text = "Output folder:", Left = 12, Top = 52, Width = 92 };
            output.Left = 108; output.Top = 48; output.Width = 560;
            output.Text = Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments);
            var browse = new Button { Text = "...", Left = 676, Top = 47, Width = 40 };
            browse.Click += (s, e) => PickOutput();

            subfolder.Text = "into a GPX subfolder";
            subfolder.Left = 12; subfolder.Top = 74; subfolder.Width = 170;
            var standLabel = new Label { Text = "Shortest stand (seconds):", Left = 190, Top = 76, Width = 150 };
            minStand.Left = 344; minStand.Top = 72; minStand.Width = 60;
            minStand.Minimum = 10; minStand.Maximum = 600; minStand.Value = 60;

            top.Controls.AddRange(new Control[] { addFiles, addFolder, clear, outLabel, output,
                browse, subfolder, standLabel, minStand });

            files.Dock = DockStyle.Fill;
            files.BackColor = Color.FromArgb(28, 31, 36);
            files.ForeColor = Color.FromArgb(237, 239, 242);
            files.SelectionMode = SelectionMode.MultiExtended;
            files.AllowDrop = true;
            files.DragEnter += (s, e) => { if (e.Data.GetDataPresent(DataFormats.FileDrop)) e.Effect = DragDropEffects.Copy; };
            files.DragDrop += (s, e) => AddPaths((string[])e.Data.GetData(DataFormats.FileDrop));

            log.Dock = DockStyle.Bottom;
            log.Height = 260;
            log.BackColor = Color.FromArgb(16, 18, 21);
            log.ForeColor = Color.FromArgb(185, 192, 199);
            log.ReadOnly = true;
            log.BorderStyle = BorderStyle.None;
            log.Font = new Font("Consolas", 8.5f);

            var bottom = new Panel { Dock = DockStyle.Bottom, Height = 76, Padding = new Padding(12) };
            convert.Text = "Convert";
            convert.Left = 12; convert.Top = 10; convert.Width = 140; convert.Height = 32;
            convert.Click += (s, e) => Run();
            progress.Left = 164; progress.Top = 18; progress.Width = 640;
            summary.Left = 12; summary.Top = 48; summary.Width = 800;
            summary.ForeColor = Color.FromArgb(154, 161, 168);
            bottom.Controls.AddRange(new Control[] { convert, progress, summary });

            Controls.Add(files);
            Controls.Add(log);
            Controls.Add(bottom);
            Controls.Add(top);

            Shown += (s, e) =>
            {
                try
                {
                    data = DataSet.Load(string.IsNullOrEmpty(dataDir) ? "data" : dataDir);
                    Say(string.Format("Loaded {0} stations, {1} junctions, {2} places.",
                        data.Stations.Count, data.Junctions.Count, data.Towns.Count));
                    Say("Add KML files, choose an output folder, then Convert.");
                }
                catch (Exception ex)
                {
                    Say("Could not load the data files: " + ex.Message);
                    convert.Enabled = false;
                }
            };
        }

        void Say(string line)
        {
            log.AppendText(line + Environment.NewLine);
            log.ScrollToCaret();
        }

        void PickFiles()
        {
            using (var d = new OpenFileDialog
            {
                Filter = "KML recordings (*.kml)|*.kml|All files (*.*)|*.*",
                Multiselect = true,
                Title = "Choose KML recordings"
            })
            {
                if (d.ShowDialog(this) == DialogResult.OK) AddPaths(d.FileNames);
            }
        }

        void PickFolder()
        {
            using (var d = new FolderBrowserDialog { Description = "Folder containing KML files" })
            {
                if (d.ShowDialog(this) != DialogResult.OK) return;
                AddPaths(Directory.GetFiles(d.SelectedPath, "*.kml", SearchOption.AllDirectories));
            }
        }

        void PickOutput()
        {
            using (var d = new FolderBrowserDialog { Description = "Where to write the GPX files" })
            {
                if (d.ShowDialog(this) == DialogResult.OK) output.Text = d.SelectedPath;
            }
        }

        void AddPaths(IEnumerable<string> paths)
        {
            if (paths == null) return;
            foreach (var p in paths)
            {
                if (p.EndsWith(".kml", StringComparison.OrdinalIgnoreCase) && !files.Items.Contains(p))
                    files.Items.Add(p);
            }
            summary.Text = files.Items.Count + " file(s) queued";
        }

        void Run()
        {
            if (files.Items.Count == 0) { Say("Nothing to convert."); return; }
            string outDir = output.Text.Trim();
            if (outDir.Length == 0) { Say("Choose an output folder."); return; }
            bool sub = subfolder.Checked;
            int stand = (int)minStand.Value;

            convert.Enabled = false;
            progress.Maximum = files.Items.Count;
            progress.Value = 0;
            var results = new List<Result>();

            foreach (var item in files.Items)
            {
                string path = item.ToString();
                Say("Converting " + Path.GetFileName(path));
                try
                {
                    results.Add(Converter.Convert(path, data, outDir, sub, stand, Say));
                }
                catch (Exception ex)
                {
                    Say("  FAILED: " + ex.Message);
                }
                progress.Value = Math.Min(progress.Maximum, progress.Value + 1);
                Application.DoEvents();
            }

            convert.Enabled = true;
            summary.Text = string.Format("{0} converted, {1} point(s) total",
                results.Count, results.Sum(r => r.Points));
            if (results.Count > 0)
            {
                dialogDone(results, sub ? Path.Combine(outDir, "GPX") : outDir);
            }
        }

        void dialogDone(List<Result> results, string folder)
        {
            var ask = MessageBox.Show(this,
                string.Format("{0} file(s) converted to:\n{1}\n\nOpen the folder?",
                    results.Count, folder),
                "Done", MessageBoxButtons.YesNo, MessageBoxIcon.Information);
            if (ask == DialogResult.Yes)
            {
                try { System.Diagnostics.Process.Start("explorer.exe", "\"" + folder + "\""); }
                catch { }
            }
        }
    }

    public static class Program
    {
        [STAThread]
        public static void RunGui(string dataDir)
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new Form1(dataDir));
        }

        /// <summary>Headless mode, for scripting and for checking the conversion.</summary>
        public static int RunCli(string[] files, string outDir, bool intoSubfolder,
                                 int minStand, string dataDir)
        {
            var data = DataSet.Load(dataDir);
            int ok = 0;
            foreach (var f in files)
            {
                Console.WriteLine("Converting " + Path.GetFileName(f));
                try
                {
                    var r = Converter.Convert(f, data, outDir, intoSubfolder, minStand,
                        m => Console.WriteLine(m));
                    ok++;
                }
                catch (Exception ex)
                {
                    Console.WriteLine("  FAILED: " + ex.Message);
                }
            }
            return ok == files.Length ? 0 : 1;
        }
    }
}
'@

Add-Type -TypeDefinition $source -ReferencedAssemblies @(
    'System.dll', 'System.Core.dll', 'System.Xml.dll', 'System.Xml.Linq.dll',
    'System.Windows.Forms.dll', 'System.Drawing.dll'
) -Language CSharp

if ($Cli) {
    # When launched with -File, PowerShell hands over one raw string, so accept a folder
    # or a semicolon-separated list as well as a proper array.
    if ($Folder) {
        if (-not (Test-Path -LiteralPath $Folder)) { Write-Error "No such folder: $Folder"; exit 2 }
        $Files = Get-ChildItem -LiteralPath $Folder -Filter *.kml -Recurse |
                 ForEach-Object { $_.FullName }
    } elseif ($Files -and $Files.Count -eq 1 -and $Files[0] -match '[;]') {
        $Files = $Files[0] -split ';' | ForEach-Object { $_.Trim() } | Where-Object { $_ }
    }
    if (-not $Files -or $Files.Count -eq 0) {
        Write-Error "No KML files given. Use -Folder or -Files."
        exit 2
    }
    if (-not $OutDir) { $OutDir = Split-Path -Parent $Files[0] }
    exit [KmlConverter.Program]::RunCli($Files, $OutDir, [bool]$IntoSubfolder, $MinStandSeconds, (Join-Path $PSScriptRoot 'data'))
}

[KmlConverter.Program]::RunGui((Join-Path $PSScriptRoot 'data'))
