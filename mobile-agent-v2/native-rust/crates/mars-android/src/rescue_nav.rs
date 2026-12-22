use std::{
    fmt::Write as _,
    path::Path,
    sync::{Arc, Mutex},
};

use roxmltree::{Document, Node, ParsingOptions};
use rusqlite::{params, Connection};

use crate::{
    offline_database_error, open_offline_database, sanitize_detail, CoordinateDto,
    OfflineNativeError, RescueCategoryDto, RescuePoiDto, RouteGuidanceDto, RouteWaypointDto,
};

const EARTH_RADIUS_M: f64 = 6_371_000.0;
const GPX_NS: &str = "http://www.topografix.com/GPX/1/1";
const MAX_GPX_BYTES: usize = 16 * 1024 * 1024;

type Point = (f64, f64);

fn invalid(msg: &str) -> OfflineNativeError {
    OfflineNativeError::InvalidInput { msg: msg.into() }
}

fn validate((lat, lon): Point) -> Result<(), OfflineNativeError> {
    if (-90.0..=90.0).contains(&lat) && (-180.0..=180.0).contains(&lon) {
        Ok(())
    } else {
        Err(invalid("latitude or longitude out of range"))
    }
}

fn longitude_delta(degrees: f64) -> f64 {
    if degrees > 180.0 {
        degrees - 360.0
    } else if degrees < -180.0 {
        degrees + 360.0
    } else {
        degrees
    }
}

fn angular_distance((lat1, lon1): Point, (lat2, lon2): Point) -> f64 {
    if lat1 == lat2 && (longitude_delta(lon2 - lon1) == 0.0 || lat1.abs() == 90.0) {
        return 0.0;
    }
    let delta_lat = (lat2 - lat1).to_radians();
    let delta_lon = longitude_delta(lon2 - lon1).to_radians();
    let h = (delta_lat / 2.0).sin().powi(2)
        + lat1.to_radians().cos() * lat2.to_radians().cos() * (delta_lon / 2.0).sin().powi(2);
    2.0 * h.clamp(0.0, 1.0).sqrt().asin()
}

fn bearing((lat1, lon1): Point, (lat2, lon2): Point, angle: f64) -> f64 {
    if angle == 0.0 || angle == std::f64::consts::PI {
        return 0.0; // No unique direction at coincident or antipodal points.
    }
    let (sin1, cos1) = lat1.to_radians().sin_cos();
    let (sin2, cos2) = lat2.to_radians().sin_cos();
    let (sin_lon, cos_lon) = longitude_delta(lon2 - lon1).to_radians().sin_cos();
    let degrees = (sin_lon * cos2)
        .atan2(cos1 * sin2 - sin1 * cos2 * cos_lon)
        .to_degrees()
        .rem_euclid(360.0);
    if degrees == 360.0 {
        0.0
    } else {
        degrees
    }
}

#[uniffi::export]
pub fn bearing_to_direction_zh(degrees: f64) -> String {
    if !degrees.is_finite() {
        return String::new();
    }
    const DIRECTIONS: [&str; 8] = ["北", "东北", "东", "东南", "南", "西南", "西", "西北"];
    DIRECTIONS[((degrees.rem_euclid(360.0) + 22.5) / 45.0) as usize % 8].into()
}

// Bounding rectangle of a spherical cap. A cap touching a pole spans all longitudes.
fn search_rectangle((lat, lon): Point, radius_deg: f64) -> (f64, f64, f64, f64) {
    let pad = 1e-8;
    let south = (lat - radius_deg - pad).max(-90.0);
    let north = (lat + radius_deg + pad).min(90.0);
    if south == -90.0 || north == 90.0 {
        return (south, north, -180.0, 180.0);
    }
    let span = (radius_deg.to_radians().sin() / lat.to_radians().cos())
        .clamp(-1.0, 1.0)
        .asin()
        .to_degrees()
        + pad;
    (
        south,
        north,
        longitude_delta(lon - span),
        longitude_delta(lon + span),
    )
}

#[derive(Clone, Copy)]
enum Hemisphere {
    North,
    South,
    East,
    West,
}

impl Hemisphere {
    fn is_latitude(self) -> bool {
        matches!(self, Self::North | Self::South)
    }

    fn is_negative(self) -> bool {
        matches!(self, Self::South | Self::West)
    }
}

#[derive(Clone, Copy)]
enum CoordinateToken<'a> {
    Number(&'a str),
    Unit(usize),
    Direction(Hemisphere),
    Separator,
}

fn coordinate_tokens(input: &str) -> Option<Vec<(CoordinateToken<'_>, bool)>> {
    let is_numeric = |ch: char| ch.is_ascii_digit() || matches!(ch, '+' | '-' | '.');
    let mut tokens = Vec::new();
    let mut chars = input.char_indices().peekable();
    let mut space_before = false;
    while let Some((start, ch)) = chars.next() {
        if ch.is_whitespace() {
            space_before = true;
            continue;
        }
        use CoordinateToken::*;
        use Hemisphere::*;
        let token = match ch {
            'N' | 'n' | '北' => Direction(North),
            'S' | 's' | '南' => Direction(South),
            'E' | 'e' | '东' => Direction(East),
            'W' | 'w' | '西' => Direction(West),
            '°' | '度' => Unit(0),
            '\'' | '′' | '’' | '分' => Unit(1),
            '"' | '″' | '”' | '秒' => Unit(2),
            ',' | '，' | ';' | '；' => Separator,
            ch if is_numeric(ch) => {
                while chars.next_if(|&(_, ch)| is_numeric(ch)).is_some() {}
                let end = chars.peek().map_or(input.len(), |&(index, _)| index);
                Number(&input[start..end])
            }
            _ => return None,
        };
        match ch {
            '北' | '南' => {
                chars.next_if(|&(_, c)| c == '纬');
            }
            '东' | '西' => {
                chars.next_if(|&(_, c)| c == '经');
            }
            _ => {}
        }
        tokens.push((token, space_before));
        space_before = false;
    }
    Some(tokens)
}

fn coordinate_component(
    mut tokens: &[(CoordinateToken<'_>, bool)],
) -> Option<(f64, Option<Hemisphere>)> {
    use CoordinateToken::*;
    let hemisphere = if let Some(((Direction(dir), _), rest)) = tokens.split_first() {
        tokens = rest;
        Some(*dir)
    } else if let Some(((Direction(dir), _), rest)) = tokens.split_last() {
        tokens = rest;
        Some(*dir)
    } else {
        None
    };
    let mut fields = [0.0_f64; 3];
    let mut count = 0;
    let mut negative = false;
    while let Some(((Number(raw), _), rest)) = tokens.split_first() {
        let value: f64 = raw.parse().ok()?;
        if !value.is_finite() || count == fields.len() {
            return None;
        }
        if count == 0 {
            negative = hemisphere.map_or(value.is_sign_negative(), Hemisphere::is_negative);
            if hemisphere.is_some()
                && raw.starts_with(['+', '-'])
                && value.is_sign_negative() != negative
            {
                return None;
            }
        } else if raw.starts_with(['+', '-']) || value >= 60.0 {
            return None;
        }
        fields[count] = value.abs();
        tokens = match rest.split_first() {
            Some(((Unit(unit), _), tail)) if *unit == count => tail,
            _ => rest,
        };
        count += 1;
    }
    if count == 0 || !tokens.is_empty() || fields[..count - 1].iter().any(|v| v.fract() != 0.0) {
        return None;
    }
    // Reject out-of-range minutes or seconds at an axis endpoint even if addition rounds down.
    let max = if hemisphere.is_some_and(Hemisphere::is_latitude) {
        90.0
    } else {
        180.0
    };
    if fields[0] > max || fields[0] == max && (fields[1] != 0.0 || fields[2] != 0.0) {
        return None;
    }
    let value = fields[0] + fields[1] / 60.0 + fields[2] / 3600.0;
    Some((if negative { -value } else { value }, hemisphere))
}

fn coordinate_pair(
    first: &[(CoordinateToken<'_>, bool)],
    second: &[(CoordinateToken<'_>, bool)],
) -> Option<CoordinateDto> {
    let (a, axis_a) = coordinate_component(first)?;
    let (b, axis_b) = coordinate_component(second)?;
    let lat_first = match (
        axis_a.map(Hemisphere::is_latitude),
        axis_b.map(Hemisphere::is_latitude),
    ) {
        (Some(a), Some(b)) if a == b => return None,
        (Some(a), _) => a,
        (_, Some(b)) => !b,
        _ => true,
    };
    let (lat, lon) = if lat_first { (a, b) } else { (b, a) };
    validate((lat, lon)).ok()?;
    Some(CoordinateDto { lat, lon })
}

fn parse_coordinates(input: &str) -> Option<CoordinateDto> {
    use CoordinateToken::*;
    let tokens = coordinate_tokens(input)?;
    if let Some(separator) = tokens
        .iter()
        .position(|(token, _)| matches!(token, Separator))
    {
        return coordinate_pair(&tokens[..separator], &tokens[separator + 1..]);
    }
    if tokens.iter().all(|(token, _)| matches!(token, Number(_))) {
        // Bare whitespace-separated numbers use equal-width components: DD, DM or DMS.
        if !matches!(tokens.len(), 2 | 4 | 6) {
            return None;
        }
        let (first, second) = tokens.split_at(tokens.len() / 2);
        return coordinate_pair(first, second);
    }
    // Prefer a boundary at whitespace, so both "30N 50" and "30 N50" work.
    for prefer_space in [true, false] {
        let mut result = None;
        for (index, &(_, space_before)) in tokens.iter().enumerate().skip(1) {
            if space_before == prefer_space {
                if let Some(point) = coordinate_pair(&tokens[..index], &tokens[index..]) {
                    if result.is_some_and(|other| other != point) {
                        return None;
                    }
                    result = Some(point);
                }
            }
        }
        if result.is_some() {
            return result;
        }
    }
    None
}

#[derive(uniffi::Object)]
pub struct RescueNavEngine {
    poi: Option<Mutex<Connection>>,
    has_description: bool,
}

#[uniffi::export]
impl RescueNavEngine {
    #[uniffi::constructor]
    pub fn open(poi_db_path: Option<String>) -> Result<Arc<Self>, OfflineNativeError> {
        let poi = poi_db_path
            .map(|path| open_offline_database(Path::new(&path)))
            .transpose()?;
        let mut has_description = false;
        if let Some(conn) = &poi {
            conn.prepare("SELECT id, name, category, lat, lon FROM pois LIMIT 0")
                .map_err(offline_database_error)?;
            has_description = conn.query_row(
                "SELECT EXISTS(SELECT 1 FROM pragma_table_info('pois') WHERE name = 'description' COLLATE NOCASE)",
                [], |row| row.get(0),
            ).map_err(offline_database_error)?;
        }
        Ok(Arc::new(Self {
            poi: poi.map(Mutex::new),
            has_description,
        }))
    }

    /// Parse DD, DM or DMS. Without hemisphere markers, latitude comes first.
    /// A comma or semicolon separates components of different lengths.
    pub fn parse_coordinate_string(
        &self,
        input: String,
    ) -> Result<CoordinateDto, OfflineNativeError> {
        let result = (input.len() <= 256)
            .then(|| parse_coordinates(&input))
            .flatten();
        result.ok_or_else(|| OfflineNativeError::Parse {
            msg: "expected a latitude and longitude in DD, DM or DMS; use a comma between coordinates".into(),
        })
    }

    /// Project a point on the same spherical Earth model used by the distance calculation.
    /// The bearing is clockwise from north. At a pole the input longitude defines local north.
    pub fn project_waypoint(
        &self,
        lat: f64,
        lon: f64,
        bearing_deg: f64,
        distance_m: f64,
    ) -> Result<CoordinateDto, OfflineNativeError> {
        validate((lat, lon))?;
        if !bearing_deg.is_finite() || !distance_m.is_finite() || distance_m < 0.0 {
            return Err(invalid(
                "bearing must be finite and distance must be finite and nonnegative",
            ));
        }
        let angle = (distance_m % (std::f64::consts::TAU * EARTH_RADIUS_M)) / EARTH_RADIUS_M;
        if angle == 0.0 {
            return Ok(CoordinateDto { lat, lon });
        }
        let (sin_angle, cos_angle) = angle.sin_cos();
        let (sin_lat, cos_lat) = lat.to_radians().sin_cos();
        let (sin_bearing, cos_bearing) = bearing_deg.rem_euclid(360.0).to_radians().sin_cos();
        // Rotate in the local meridian frame. This keeps longitude well-defined when
        // leaving either pole. Longitude at a destination pole has no geometric meaning.
        let x = cos_lat * cos_angle - sin_lat * sin_angle * cos_bearing;
        let y = sin_angle * sin_bearing;
        let z = sin_lat * cos_angle + cos_lat * sin_angle * cos_bearing;
        let horizontal = x.hypot(y);
        let destination_lat = z.atan2(horizontal).to_degrees();
        let destination_lon = if horizontal < 1e-15 {
            lon
        } else {
            let raw = lon + y.atan2(x).to_degrees();
            longitude_delta(if raw == 180.0 { -180.0 } else { raw })
        };
        Ok(CoordinateDto {
            lat: destination_lat,
            lon: destination_lon,
        })
    }

    /// Returns [distance in metres, initial bearing clockwise from north in degrees].
    pub fn compute_distance_and_bearing(
        &self,
        from_lat: f64,
        from_lon: f64,
        to_lat: f64,
        to_lon: f64,
    ) -> Result<Vec<f64>, OfflineNativeError> {
        let from = (from_lat, from_lon);
        let to = (to_lat, to_lon);
        validate(from)?;
        validate(to)?;
        let angle = angular_distance(from, to);
        Ok(vec![EARTH_RADIUS_M * angle, bearing(from, to, angle)])
    }

    pub fn find_nearest_pois(
        &self,
        lat: f64,
        lon: f64,
        category: RescueCategoryDto,
        limit: u32,
    ) -> Result<Vec<RescuePoiDto>, OfflineNativeError> {
        let origin = (lat, lon);
        validate(origin)?;
        let conn = self
            .poi
            .as_ref()
            .ok_or_else(|| OfflineNativeError::Database {
                msg: "poi database not opened".into(),
            })?
            .lock()
            .map_err(|_| OfflineNativeError::Database {
                msg: "poi database lock poisoned".into(),
            })?;
        let description = if self.has_description {
            "description"
        } else {
            "NULL"
        };
        let category_filter = if category == RescueCategoryDto::All {
            ""
        } else {
            " AND category = ?5"
        };
        let limit = limit.clamp(1, 50) as usize;
        let mut pois = Vec::new();
        for radius_deg in [0.05_f64, 0.25, 1.0, 180.0] {
            let (south, north, west, east) = search_rectangle(origin, radius_deg);
            let lon_filter = if west <= east {
                "lon BETWEEN ?3 AND ?4"
            } else {
                "(lon >= ?3 OR lon <= ?4)"
            };
            let mut query = conn
                .prepare_cached(&format!(
                    "SELECT CAST(id AS TEXT), name, category, lat, lon, {description}
                 FROM pois WHERE lat BETWEEN ?1 AND ?2 AND {lon_filter}{category_filter}"
                ))
                .map_err(offline_database_error)?;
            let mut rows = if category == RescueCategoryDto::All {
                query.query(params![south, north, west, east])
            } else {
                query.query(params![south, north, west, east, category.db_key()])
            }
            .map_err(offline_database_error)?;
            pois.clear();
            while let Some(row) = rows.next().map_err(offline_database_error)? {
                let point = (
                    row.get(3).map_err(offline_database_error)?,
                    row.get(4).map_err(offline_database_error)?,
                );
                if validate(point).is_err() {
                    continue;
                }
                let angle = angular_distance(origin, point);
                // Only count points inside the cap. A rectangle corner can be farther
                // away than points outside the rectangle of a smaller search radius.
                if angle > radius_deg.to_radians() {
                    continue;
                }
                let poi = RescuePoiDto {
                    id: row.get(0).map_err(offline_database_error)?,
                    name: row.get(1).map_err(offline_database_error)?,
                    category: row.get(2).map_err(offline_database_error)?,
                    lat: point.0,
                    lon: point.1,
                    description: row.get(5).map_err(offline_database_error)?,
                    distance_m: EARTH_RADIUS_M * angle,
                    bearing_deg: bearing(origin, point, angle),
                };
                let index = pois.partition_point(|other: &RescuePoiDto| {
                    other
                        .distance_m
                        .total_cmp(&poi.distance_m)
                        .then_with(|| other.id.cmp(&poi.id))
                        .is_le()
                });
                if index < limit {
                    pois.insert(index, poi);
                    pois.truncate(limit);
                }
            }
            if pois.len() == limit {
                break;
            }
        }
        Ok(pois)
    }

    /// Preserve document order across waypoints, route points and track segments.
    /// Invalid positions are skipped and the returned indices are contiguous from zero.
    pub fn parse_gpx_waypoints(
        &self,
        gpx_xml: String,
    ) -> Result<Vec<RouteWaypointDto>, OfflineNativeError> {
        let parse_error = |msg: &str| OfflineNativeError::Parse { msg: msg.into() };
        if gpx_xml.len() > MAX_GPX_BYTES {
            return Err(parse_error("GPX exceeds 16 MiB"));
        }
        let doc = Document::parse_with_options(
            &gpx_xml,
            ParsingOptions {
                allow_dtd: false,
                nodes_limit: 500_000,
            },
        )
        .map_err(|err| parse_error(&sanitize_detail(err.to_string())))?;
        let root = doc.root_element();
        let ns = root.tag_name().namespace();
        if root.tag_name().name() != "gpx"
            || !matches!(ns, None | Some(GPX_NS))
            || root
                .attribute("version")
                .is_some_and(|version| version != "1.1")
        {
            return Err(parse_error("expected a GPX 1.1 document"));
        }
        let named = |node: &Node<'_, '_>, name: &str| {
            node.is_element() && node.tag_name().namespace() == ns && node.tag_name().name() == name
        };
        let mut points = Vec::new();
        for node in root.descendants().filter(Node::is_element) {
            let Some(parent) = node.parent_element() else {
                continue;
            };
            let in_route =
                named(&node, "rtept") && named(&parent, "rte") && parent.parent() == Some(root);
            let in_track = named(&node, "trkpt")
                && named(&parent, "trkseg")
                && parent
                    .parent_element()
                    .is_some_and(|track| named(&track, "trk") && track.parent() == Some(root));
            if !(in_route || in_track || named(&node, "wpt") && parent == root) {
                continue;
            }
            let coord = |attr| {
                node.attribute(attr)
                    .and_then(|value| value.trim().parse::<f64>().ok())
            };
            let (Some(lat), Some(lon)) = (coord("lat"), coord("lon")) else {
                continue;
            };
            if validate((lat, lon)).is_err() {
                continue;
            }
            let child = |name| {
                node.children()
                    .find(|child| named(child, name))
                    .map(|child| {
                        child
                            .children()
                            .filter(Node::is_text)
                            .filter_map(|text| text.text())
                            .collect::<String>()
                    })
            };
            points.push(RouteWaypointDto {
                index: points.len() as u32,
                lat,
                lon,
                name: child("name"),
                kind: child("type"),
                ele: child("ele")
                    .and_then(|ele| ele.trim().parse::<f64>().ok())
                    .filter(|ele| ele.is_finite()),
                desc: child("desc"),
            });
        }
        if points.is_empty() {
            return Err(parse_error("GPX contains no valid waypoints"));
        }
        Ok(points)
    }

    pub fn build_gpx_xml(
        &self,
        route_name: String,
        mut waypoints: Vec<RouteWaypointDto>,
        reverse: bool,
    ) -> Result<String, OfflineNativeError> {
        validate_route(&waypoints)?;
        if reverse {
            waypoints.reverse();
        }
        let mut xml = format!("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<gpx version=\"1.1\" creator=\"Mars\" xmlns=\"{GPX_NS}\">\n<rte>\n");
        text_element(&mut xml, "name", &route_name)?;
        for point in waypoints {
            // GPX 1.1 uses [-180, 180) for longitude. Both endpoints name the same meridian.
            let lon = if point.lon == 180.0 {
                -180.0
            } else {
                point.lon
            };
            write!(xml, "<rtept lat=\"{}\" lon=\"{lon}\">", point.lat).expect("write to String");
            if let Some(ele) = point.ele {
                write!(xml, "<ele>{ele}</ele>").expect("write to String");
            }
            for (tag, text) in [
                ("name", point.name),
                ("desc", point.desc),
                ("type", point.kind),
            ] {
                if let Some(text) = text {
                    text_element(&mut xml, tag, &text)?;
                }
            }
            xml.push_str("</rtept>\n");
        }
        xml.push_str("</rte>\n</gpx>\n");
        Ok(xml)
    }

    /// Indices refer to list positions. An out-of-range target selects the nearest point.
    /// Remaining length starts at that target. Gain covers the entire supplied route.
    pub fn evaluate_route_guidance(
        &self,
        lat: f64,
        lon: f64,
        waypoints: Vec<RouteWaypointDto>,
        target_index: u32,
    ) -> Result<RouteGuidanceDto, OfflineNativeError> {
        let origin = (lat, lon);
        validate(origin)?;
        validate_route(&waypoints)?;
        let nearest = waypoints
            .iter()
            .enumerate()
            .map(|(index, waypoint)| {
                (
                    index,
                    angular_distance(origin, (waypoint.lat, waypoint.lon)),
                )
            })
            .min_by(|a, b| a.1.total_cmp(&b.1))
            .expect("route is nonempty")
            .0;
        let target = if (target_index as usize) < waypoints.len() {
            target_index as usize
        } else {
            nearest
        };
        let target_point = (waypoints[target].lat, waypoints[target].lon);
        let angle = angular_distance(origin, target_point);
        let bearing_deg = bearing(origin, target_point, angle);
        let remaining_route_m = waypoints[target..]
            .windows(2)
            .map(|p| EARTH_RADIUS_M * angular_distance((p[0].lat, p[0].lon), (p[1].lat, p[1].lon)))
            .sum();
        let total_gain_m: f64 = waypoints
            .windows(2)
            .filter_map(|p| Some((p[1].ele? - p[0].ele?).max(0.0)))
            .sum();
        if !total_gain_m.is_finite() {
            return Err(invalid("elevation gain overflow"));
        }
        Ok(RouteGuidanceDto {
            nearest_waypoint_index: nearest as u32,
            target_waypoint_index: target as u32,
            distance_to_target_m: EARTH_RADIUS_M * angle,
            bearing_to_target_deg: bearing_deg,
            direction_zh: bearing_to_direction_zh(bearing_deg),
            remaining_route_m,
            total_gain_m,
        })
    }
}

impl RescueCategoryDto {
    fn db_key(self) -> &'static str {
        match self {
            Self::All => "",
            Self::Hospital => "hospital",
            Self::Shelter => "shelter",
            Self::FirePolice => "fire_police",
            Self::Water => "water",
            Self::Fuel => "fuel",
            Self::Hub => "hub",
            Self::Town => "town",
        }
    }
}

fn validate_route(waypoints: &[RouteWaypointDto]) -> Result<(), OfflineNativeError> {
    if waypoints.is_empty() {
        return Err(invalid("waypoints is empty"));
    }
    for p in waypoints {
        validate((p.lat, p.lon))?;
        if p.ele.is_some_and(|ele| !ele.is_finite()) {
            return Err(invalid("elevation must be finite"));
        }
    }
    Ok(())
}

fn text_element(xml: &mut String, tag: &str, value: &str) -> Result<(), OfflineNativeError> {
    write!(xml, "<{tag}>").expect("write to String");
    for ch in value.chars() {
        match ch {
            '&' => xml.push_str("&amp;"),
            '<' => xml.push_str("&lt;"),
            '>' => xml.push_str("&gt;"),
            '\'' => xml.push_str("&apos;"),
            '"' => xml.push_str("&quot;"),
            '\r' => xml.push_str("&#13;"),
            '\t'
            | '\n'
            | '\u{20}'..='\u{d7ff}'
            | '\u{e000}'..='\u{fffd}'
            | '\u{10000}'..='\u{10ffff}' => xml.push(ch),
            _ => return Err(invalid("text has a character forbidden by XML 1.0")),
        }
    }
    write!(xml, "</{tag}>").expect("write to String");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tests::TempDirGuard;
    use rusqlite::DatabaseName;

    const ONE_DEGREE_M: f64 = 111_194.926_644_558_74;

    #[test]
    fn coordinates_parse_decimal_degrees_minutes_and_seconds() {
        let engine = RescueNavEngine::open(None).unwrap();
        for (input, lat, lon) in [
            ("39.5, 116.25", 39.5, 116.25),
            ("东经116°15′，北纬39°30′", 39.5, 116.25),
            ("39°30′00″N116°15′00″E", 39.5, 116.25),
            ("-39.5 +116.25", -39.5, 116.25),
            ("116.25e 39.5s", -39.5, 116.25),
            ("30N 50", 30.0, 50.0),
            ("30 N50", 50.0, 30.0),
            ("39°30′N, 116°15′W", 39.5, -116.25),
            ("39 30 -116 15", 39.5, -116.25),
            ("39 30 45 -116 15 30", 39.5125, -116.25833333333333),
            (
                "北39度30分45秒；西116度15分30秒",
                39.5125,
                -116.25833333333333,
            ),
            ("S39°30'45\" E116°15'30\"", -39.5125, 116.25833333333333),
            ("39.5; 116°15.5′", 39.5, 116.25833333333333),
            ("90°0′, -180°0′", 90.0, -180.0),
            ("-0°30′, 0.25", -0.5, 0.25),
        ] {
            let parsed = engine
                .parse_coordinate_string(input.into())
                .unwrap_or_else(|err| panic!("{input}: {err}"));
            assert!((parsed.lat - lat).abs() < 1e-12, "{input}: {parsed:?}");
            assert!((parsed.lon - lon).abs() < 1e-12, "{input}: {parsed:?}");
        }
    }

    #[test]
    fn invalid_and_ambiguous_coordinates_are_rejected() {
        let engine = RescueNavEngine::open(None).unwrap();
        for input in [
            "",
            "39.5",
            "91, 0",
            "0, 181",
            "NaN, 0",
            "0, inf",
            "1e-2, 0",
            "30 N 50",
            "30 60 15",
            "-30N, 50E",
            "+30S, 50E",
            "30N, 50S",
            "30N, N30E",
            "0, 0, 0",
            "39.5°30′, 116°15′",
            "39°30.5′45″, 116°15′",
            "39°30′60″, 0",
            "39°60′, 0",
            "39°-1′, 0",
            "39′, 0",
            "90°1′, 0",
            "0, 180°1′",
            "90°0′0.000000000001″N, 0",
        ] {
            assert!(
                matches!(
                    engine.parse_coordinate_string(input.into()),
                    Err(OfflineNativeError::Parse { .. })
                ),
                "{input}"
            );
        }
    }

    #[test]
    fn projection_agrees_with_inverse_geometry_and_handles_poles_and_wrapping() {
        let engine = RescueNavEngine::open(None).unwrap();
        let dateline = engine
            .project_waypoint(0.0, 179.5, 450.0, ONE_DEGREE_M)
            .unwrap();
        assert!(dateline.lat.abs() < 1e-12 && (dateline.lon + 179.5).abs() < 1e-12);
        let pole = engine
            .project_waypoint(89.0, 15.0, 0.0, ONE_DEGREE_M)
            .unwrap();
        assert!((pole.lat - 90.0).abs() < 1e-12);
        let from_pole = engine
            .project_waypoint(90.0, 15.0, 180.0, ONE_DEGREE_M)
            .unwrap();
        assert!((from_pole.lat - 89.0).abs() < 1e-12 && (from_pole.lon - 15.0).abs() < 1e-12);
        let roundtrip = engine
            .project_waypoint(39.9, 116.4, 317.0, 2_000_000.0)
            .unwrap();
        let result = engine
            .compute_distance_and_bearing(39.9, 116.4, roundtrip.lat, roundtrip.lon)
            .unwrap();
        assert!((result[0] - 2_000_000.0).abs() < 1e-6 && (result[1] - 317.0).abs() < 1e-10);
        assert_eq!(
            engine.project_waypoint(0.0, 180.0, 1.0, 0.0).unwrap(),
            CoordinateDto {
                lat: 0.0,
                lon: 180.0
            }
        );
        for (lat, lon, bearing, distance) in [
            (91.0, 0.0, 0.0, 0.0),
            (0.0, 0.0, f64::NAN, 0.0),
            (0.0, 0.0, 0.0, -1.0),
            (0.0, 0.0, 0.0, f64::INFINITY),
        ] {
            assert!(matches!(
                engine.project_waypoint(lat, lon, bearing, distance),
                Err(OfflineNativeError::InvalidInput { .. })
            ));
        }
    }

    #[test]
    fn geometry_checks_known_coordinates_and_degenerate_cases() {
        let engine = RescueNavEngine::open(None).unwrap();
        let east = engine
            .compute_distance_and_bearing(0.0, 0.0, 0.0, 1.0)
            .unwrap();
        assert!((east[0] - ONE_DEGREE_M).abs() < 1e-6);
        assert_eq!(east[1], 90.0);
        let across = engine
            .compute_distance_and_bearing(0.0, 179.0, 0.0, -179.0)
            .unwrap();
        assert!((across[0] - 2.0 * ONE_DEGREE_M).abs() < 1e-6);
        assert_eq!(across[1], 90.0);
        assert_eq!(
            engine
                .compute_distance_and_bearing(90.0, 0.0, 90.0, 90.0)
                .unwrap(),
            [0.0, 0.0]
        );
        let antipodal = engine
            .compute_distance_and_bearing(0.0, 0.0, 0.0, 180.0)
            .unwrap();
        assert!((antipodal[0] - std::f64::consts::PI * EARTH_RADIUS_M).abs() < 1e-6);
        for (i, label) in ["北", "东北", "东", "东南", "南", "西南", "西", "西北"]
            .iter()
            .enumerate()
        {
            assert_eq!(bearing_to_direction_zh(i as f64 * 45.0), *label);
        }
        assert_eq!(bearing_to_direction_zh(359.0), "北");
        assert_eq!(bearing_to_direction_zh(-90.0), "西");
        assert_eq!(bearing_to_direction_zh(22.5), "东北");
        assert_eq!(bearing_to_direction_zh(f64::NAN), "");
        for (lat, lon) in [
            (91.0, 0.0),
            (0.0, 181.0),
            (f64::NAN, 1.0),
            (0.0, f64::INFINITY),
        ] {
            assert!(matches!(
                engine.compute_distance_and_bearing(0.0, 0.0, lat, lon),
                Err(OfflineNativeError::InvalidInput { .. })
            ));
        }
        assert!(
            matches!(engine.find_nearest_pois(0.0, 0.0, RescueCategoryDto::All, 1),
            Err(OfflineNativeError::Database { msg }) if msg == "poi database not opened")
        );
    }

    #[test]
    fn pois_use_read_only_category_filter_and_true_nearest_order() {
        let tmp = TempDirGuard::new("poi");
        let path = tmp.path().join("rescue_poi.db");
        // Writable access is confined to creating the test fixture.
        let fixture = Connection::open(&path).unwrap();
        fixture.execute_batch("CREATE TABLE pois(id INTEGER PRIMARY KEY, name TEXT, category TEXT, lat REAL, lon REAL);").unwrap();
        for (name, category, lat, lon) in [
            ("corner", "hospital", 0.049, 0.049),
            ("outside", "hospital", 0.051, 0.0),
            ("water", "water", 0.003, 0.0),
            ("overline", "fuel", 0.0, -179.99),
            ("same-side", "fuel", 0.0, 179.96),
            ("north-pole", "hub", 89.99, -140.0),
            ("far-town", "town", -30.0, -70.0),
        ] {
            fixture
                .execute(
                    "INSERT INTO pois(name, category, lat, lon) VALUES (?1, ?2, ?3, ?4)",
                    params![name, category, lat, lon],
                )
                .unwrap();
        }
        drop(fixture);
        let engine = RescueNavEngine::open(Some(path.to_string_lossy().into_owned())).unwrap();
        assert!(engine
            .poi
            .as_ref()
            .unwrap()
            .lock()
            .unwrap()
            .is_readonly(DatabaseName::Main)
            .unwrap());
        let hospitals = engine
            .find_nearest_pois(0.0, 0.0, RescueCategoryDto::Hospital, 2)
            .unwrap();
        assert_eq!(
            hospitals
                .iter()
                .map(|p| p.name.as_str())
                .collect::<Vec<_>>(),
            ["outside", "corner"]
        );
        assert_eq!(
            engine
                .find_nearest_pois(0.0, 0.0, RescueCategoryDto::All, 0)
                .unwrap()[0]
                .name,
            "water"
        );
        assert_eq!(
            engine
                .find_nearest_pois(0.0, 179.999, RescueCategoryDto::Fuel, 1)
                .unwrap()[0]
                .name,
            "overline"
        );
        assert_eq!(
            engine
                .find_nearest_pois(89.98, 40.0, RescueCategoryDto::Hub, 1)
                .unwrap()[0]
                .name,
            "north-pole"
        );
        assert_eq!(
            engine
                .find_nearest_pois(0.0, 0.0, RescueCategoryDto::Town, 1)
                .unwrap()[0]
                .name,
            "far-town"
        );
    }

    #[test]
    fn pois_preserve_descriptions_and_break_distance_ties_by_id() {
        let tmp = TempDirGuard::new("poi_description");
        let path = tmp.path().join("rescue_poi.db");
        let open = || RescueNavEngine::open(Some(path.to_string_lossy().into_owned()));
        assert!(matches!(open(), Err(OfflineNativeError::Database { .. })));
        assert!(!path.exists());
        Connection::open(&path).unwrap().execute_batch(
            "CREATE TABLE pois(id TEXT PRIMARY KEY, name TEXT, category TEXT, lat REAL, lon REAL, description TEXT);
             INSERT INTO pois VALUES ('b', 'west', 'fire_police', 0, -0.01, NULL),
                                     ('a', 'east', 'fire_police', 0, 0.01, '东门'),
                                     ('c', 'near', 'shelter', 0, 0, NULL);"
        ).unwrap();
        let pois = open()
            .unwrap()
            .find_nearest_pois(0.0, 0.0, RescueCategoryDto::FirePolice, 3)
            .unwrap();
        assert_eq!(pois.len(), 2);
        assert_eq!(pois[0].id, "a");
        assert_eq!(pois[0].bearing_deg, 90.0);
        assert_eq!(pois[0].description.as_deref(), Some("东门"));
        assert_eq!(pois[1].bearing_deg, 270.0);
        assert_eq!(pois[1].description, None);
    }

    #[test]
    fn gpx_uses_document_order_and_ignores_extension_points() {
        let engine = RescueNavEngine::open(None).unwrap();
        let xml = r#"<gpx version="1.1" xmlns:x="urn:extensions">
            <wpt lat="0" lon="180"><name>first</name></wpt>
            <rte><rtept lat="2" lon="0"/><x:rtept lat="1" lon="0"/></rte>
            <trk><trkseg><trkpt lat="1" lon="0"><ele>NaN</ele></trkpt></trkseg>
            <trkseg><trkpt lat="3" lon="0"/></trkseg></trk>
        </gpx>"#;
        let points = engine.parse_gpx_waypoints(xml.into()).unwrap();
        let serialized = engine.build_gpx_xml("示例".into(), points, false).unwrap();
        let loaded = engine.parse_gpx_waypoints(serialized).unwrap();
        assert_eq!(
            loaded.iter().map(|p| p.lat).collect::<Vec<_>>(),
            [0.0, 2.0, 1.0, 3.0]
        );
        assert_eq!(loaded[0].lon, -180.0);
        assert_eq!(loaded[2].ele, None);
        assert_eq!(loaded[3].index, 3);
    }

    #[test]
    fn gpx_parses_namespaces_and_round_trips_reversed_routes() {
        let engine = RescueNavEngine::open(None).unwrap();
        let xml = r#"<g:gpx xmlns:g="http://www.topografix.com/GPX/1/1" version="1.1">
          <g:wpt lat="0" lon="0"><g:name>A&amp;B</g:name><g:ele>2.5</g:ele><g:desc><![CDATA[<hint>]]></g:desc><g:type>水</g:type></g:wpt>
          <g:wpt lat="91" lon="0"/>
          <g:trk><g:trkseg><g:trkpt lat="0" lon="1"><g:name>终点</g:name></g:trkpt></g:trkseg></g:trk>
          <g:extensions><g:wpt lat="1" lon="0"/></g:extensions>
        </g:gpx>"#;
        let points = engine.parse_gpx_waypoints(xml.into()).unwrap();
        assert_eq!(points.len(), 2);
        assert_eq!(points[0].name.as_deref(), Some("A&B"));
        assert_eq!(points[0].desc.as_deref(), Some("<hint>"));
        assert_eq!(points[0].kind.as_deref(), Some("水"));
        assert_eq!(points[0].ele, Some(2.5));
        assert_eq!(points[1].ele, None);
        let exported = engine
            .build_gpx_xml("R & <\"'>".into(), points.clone(), true)
            .unwrap();
        assert!(exported.contains("R &amp; &lt;&quot;&apos;&gt;"));
        assert!(exported.contains("<desc>&lt;hint&gt;</desc><type>水</type>"));
        let reversed = engine.parse_gpx_waypoints(exported).unwrap();
        assert_eq!((reversed[0].index, reversed[0].lon), (0, 1.0));
        assert_eq!((reversed[1].index, reversed[1].lon), (1, 0.0));
        assert_eq!(reversed[1].name, points[0].name);
        assert!(engine.build_gpx_xml("\0".into(), points, false).is_err());
        for bad in [
            "<gpx>",
            "<other><wpt lat=\"0\" lon=\"0\"/></other>",
            "<gpx><wpt lat=\"NaN\" lon=\"0\"/></gpx>",
            "<!DOCTYPE gpx [<!ENTITY x 'test'>]><gpx><wpt lat=\"0\" lon=\"0\"/></gpx>",
        ] {
            assert!(matches!(
                engine.parse_gpx_waypoints(bad.into()),
                Err(OfflineNativeError::Parse { .. })
            ));
        }
    }

    #[test]
    fn guidance_uses_route_order_and_accumulates_positive_elevation_only() {
        let engine = RescueNavEngine::open(None).unwrap();
        let points: Vec<_> = [2.0, 7.0, 3.0, 5.0]
            .into_iter()
            .enumerate()
            .map(|(i, ele)| RouteWaypointDto {
                index: 99,
                lat: 0.0,
                lon: i as f64,
                name: None,
                kind: None,
                ele: Some(ele),
                desc: None,
            })
            .collect();
        let result = engine
            .evaluate_route_guidance(0.0, 0.0, points.clone(), 1)
            .unwrap();
        assert_eq!(
            (result.nearest_waypoint_index, result.target_waypoint_index),
            (0, 1)
        );
        assert!((result.distance_to_target_m - ONE_DEGREE_M).abs() < 1e-6);
        assert_eq!(result.bearing_to_target_deg, 90.0);
        assert_eq!(result.direction_zh, "东");
        assert!((result.remaining_route_m - 2.0 * ONE_DEGREE_M).abs() < 1e-6);
        assert_eq!(result.total_gain_m, 7.0);
        let fallback = engine
            .evaluate_route_guidance(0.0, 2.0, points.clone(), u32::MAX)
            .unwrap();
        assert_eq!(
            (
                fallback.nearest_waypoint_index,
                fallback.target_waypoint_index
            ),
            (2, 2)
        );
        assert!(engine.evaluate_route_guidance(0.0, 0.0, vec![], 0).is_err());
        let mut bad = points;
        bad[3].lon = 181.0;
        assert!(engine
            .evaluate_route_guidance(0.0, 0.0, bad.clone(), 0)
            .is_err());
        assert!(engine.build_gpx_xml("invalid".into(), bad, false).is_err());
    }
}
