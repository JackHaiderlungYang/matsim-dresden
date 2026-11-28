package org.matsim.analysis;

import com.github.luben.zstd.ZstdInputStream;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.matsim.api.core.v01.Coord;
import org.matsim.core.utils.geometry.transformations.TransformationFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Keeps the existing all-car A4 analysis and adds person-only baseline users of two central bridges.
 * Central bridge outputs count completed car network legs, not persons or all-mode trips.
 * A leg touching any verified bridge link is a bridge-use observation, not proof of an end-to-end crossing.
 * A baseline leg using both central bridges is counted in each bridge cohort; do not sum cohorts.
 * A centre through-trip detour requires a unique match by driver and exact origin and destination
 * link IDs, with both endpoints outside the centre, prior use of centre links, and new bridge
 * use without visiting the centre. Ambiguous or unmatched policy trips are counted separately.
 */
final class A4BridgeRouteAnalysis {
	// Verified car-accessible links in the baseline network, including both directions.
	private static final Set<String> MARIEN = Set.of(
		"-3358967", "-366341913", "-488766980", "3358967", "366341913", "761288685");
	private static final Set<String> CAROLA = Set.of("4214231", "901959078");

	record Route(String start, boolean centre, boolean ne, boolean sw,
				 boolean marien, boolean carola) {
		Route visit(String link, Set<String> area) {
			return new Route(start, centre || area.contains(link),
				ne || "31059226".equals(link), sw || "318199257".equals(link),
				marien || MARIEN.contains(link), carola || CAROLA.contains(link));
		}
	}

	record OD(String person, String start, String end) {}
	record Active(String person, Route route, double departure) {}
	record Trip(Route route, boolean outside, double departure, double arrival) {}

	static Map<OD, List<Trip>> load(Path file, Set<String> area) throws IOException, XMLStreamException {
		var factory = XMLInputFactory.newFactory();
		factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
		var active = new HashMap<String, Active>();
		var trips = new HashMap<OD, List<Trip>>();
		try (var input = new ZstdInputStream(Files.newInputStream(file))) {
			var r = factory.createXMLStreamReader(input);
			try {
				while (r.hasNext()) {
					if (r.next() != XMLStreamConstants.START_ELEMENT || !r.getLocalName().equals("event")) continue;
					String type = r.getAttributeValue(null, "type");
					if (!type.equals("vehicle enters traffic") && !type.equals("entered link") &&
						!type.equals("vehicle leaves traffic")) continue;
					String vehicle = r.getAttributeValue(null, "vehicle");
					String link = r.getAttributeValue(null, "link");
					if (type.equals("vehicle enters traffic")) {
						if ("car".equals(r.getAttributeValue(null, "networkMode"))) {
							active.put(
								vehicle,
								new Active(
									r.getAttributeValue(null, "person"),
									new Route(link, false, false, false, false, false)
										.visit(link, area),
									Double.parseDouble(attr(r, "time"))
								)
							);
						}
					} else {
						Active current = active.get(vehicle);
						if (current == null) continue;
						Route route = current.route().visit(link, area);
						if (type.equals("entered link")) {
							active.put(vehicle, new Active(current.person(), route, current.departure()));
						} else {
							active.remove(vehicle);
							var od = new OD(current.person(), route.start(), link);
							trips.computeIfAbsent(od, key -> new ArrayList<>())
							.add(new Trip(route, !area.contains(route.start()) && !area.contains(link),
								current.departure(), Double.parseDouble(attr(r, "time"))));
						}
					}
				}
			} finally {
				r.close();
			}
		}
		return trips;
	}

	static boolean bridge(Trip trip, boolean southwest) {
		return southwest ? trip.route().sw() : trip.route().ne();
	}

	private static void compare(CSVPrinter csv, String scenario, Map<OD, List<Trip>> base, Map<OD, List<Trip>> policy, boolean southwest) throws IOException {
		int baseline = 0, current = 0, retained = 0, newMatched = 0, priorCentre = 0,
			avoidedCentre = 0, avoidedThrough = 0, ambiguousOrUnmatched = 0, stoppedMatched = 0;
		for (var entry : base.values()) for (Trip trip : entry) if (bridge(trip, southwest)) baseline++;
		for (var entry : policy.entrySet()) {
			var old = base.get(entry.getKey());
			var now = entry.getValue();
			for (Trip trip : now) {
				if (!bridge(trip, southwest)) continue;
				current++;
				if (old == null || old.size() != 1 || now.size() != 1) {
					ambiguousOrUnmatched++;
					continue;
				}
				Trip previous = old.getFirst();
				if (bridge(previous, southwest)) {
					retained++;
				} else {
					newMatched++;
					if (previous.route().centre()) {
						priorCentre++;
						if (!trip.route().centre()) {
							avoidedCentre++;
							if (previous.outside()) avoidedThrough++;
						}
					}
				}
			}
			if (old != null && old.size() == 1 && now.size() == 1 &&
				bridge(old.getFirst(), southwest) && !bridge(now.getFirst(), southwest)) stoppedMatched++;
		}
		csv.printRecord(scenario, southwest ? "southwest" : "northeast", baseline,
			current, retained, newMatched, priorCentre, avoidedCentre, avoidedThrough,
			ambiguousOrUnmatched, stoppedMatched,
			newMatched == 0 ? "" : String.format(Locale.ROOT, "%.2f", 100.0 * avoidedThrough / newMatched));
	}

	// Use the same baseline set of car-accessible links in the policy rectangle for every comparison.
	private static Set<String> readPolicyLinks(Path file) throws IOException, XMLStreamException {
		var transform = TransformationFactory.getCoordinateTransformation("WGS84", "EPSG:25832");
		Coord southwest = transform.transform(new Coord(13.724, 51.049));
		Coord northeast = transform.transform(new Coord(13.748, 51.064));
		var nodes = new HashMap<String, Coord>();
		var links = new HashSet<String>();
		var factory = XMLInputFactory.newFactory();
		factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
		try (var input = new ZstdInputStream(Files.newInputStream(file))) {
			var reader = factory.createXMLStreamReader(input);
			try {
				while (reader.hasNext()) {
					if (reader.next() != XMLStreamConstants.START_ELEMENT) continue;
					if ("node".equals(reader.getLocalName())) {
						nodes.put(attr(reader, "id"), new Coord(
							Double.parseDouble(attr(reader, "x")), Double.parseDouble(attr(reader, "y"))));
					} else if ("link".equals(reader.getLocalName()) &&
						Arrays.asList(attr(reader, "modes").split(",")).contains("car")) {
						Coord from = nodes.get(attr(reader, "from"));
						Coord to = nodes.get(attr(reader, "to"));
						double x = (from.getX() + to.getX()) / 2;
						double y = (from.getY() + to.getY()) / 2;
						if (x >= southwest.getX() && x <= northeast.getX() &&
							y >= southwest.getY() && y <= northeast.getY()) {
							links.add(attr(reader, "id"));
						}
					}
				}
			} finally {
				reader.close();
			}
		}
		if (links.isEmpty()) throw new IOException("No car links found in the policy area: " + file);
		return links;
	}

	private static String attr(XMLStreamReader reader, String name) {
		return reader.getAttributeValue(null, name);
	}

	static void write(Path input, Path output, List<String> runs) throws IOException, XMLStreamException {
		Path baselineFolder = input.resolve(runs.getFirst());
		Set<String> area = readPolicyLinks(baselineFolder.resolve("dresden-v1.1-1pct.output_network.xml.zst"));
		var baseline = load(events(baselineFolder), area);
		Path centralOutput = output.resolveSibling("central-bridge-route-changes.csv");
		Set<String> baselineResidents = readResidents(baselineFolder);
		var baselineTrips = readObservedTrips(baselineFolder, baselineResidents);
		var ages = readAges(baselineFolder);
		try (var writer = Files.newBufferedWriter(output);
			 var centralWriter = Files.newBufferedWriter(centralOutput);
			 var detailWriter = Files.newBufferedWriter(output.resolveSibling("central-bridge-mode-reaction-detailed.csv"));
			 var details = new CSVPrinter(detailWriter, CSVFormat.DEFAULT);
			 var central = new CSVPrinter(centralWriter, CSVFormat.DEFAULT);
			 var csv = new CSVPrinter(writer, CSVFormat.DEFAULT)) {
			details.printRecord("scenario", "baseline_bridge", "person_id", "age", "trip_number",
				"destination_activity_type", "baseline_mode", "policy_mode", "matching_status",
				"policy_route", "baseline_travel_seconds", "policy_travel_seconds", "travel_change_seconds",
				"baseline_wait_seconds", "policy_wait_seconds", "baseline_distance_m", "policy_distance_m",
				"distance_change_m");
			central.printRecord("scenario", "baseline_bridge", "baseline_bridge_trips_sample",
				"baseline_bridge_persons_sample", "baseline_trips_both_endpoints_outside_area",
				"retained_original_bridge", "other_central_bridge", "a4_bridge",
				"multiple_alternative_bridges", "matched_without_recognized_bridge",
				"unmatched_or_ambiguous", "population_scope");
			csv.printRecord("scenario", "direction", "baseline_bridge_trips_sample", "policy_bridge_trips_sample",
				"retained_matched", "new_matched", "new_matched_previously_used_centre",
				"new_matched_now_avoids_centre", "confirmed_centre_through_trip_detours",
				"unmatched_or_ambiguous_policy_bridge_trips", "stopped_using_bridge_matched",
				"confirmed_detours_pct_of_new_matched");
			for (String run : runs.subList(1, runs.size())) {
				var policy = load(events(input.resolve(run)), area);
				compare(csv, run, baseline, policy, false);
				compare(csv, run, baseline, policy, true);
				Set<String> policyResidents = readResidents(input.resolve(run));
				compareCentral(central, run, baseline, policy, baselineResidents, policyResidents, false);
				compareCentral(central, run, baseline, policy, baselineResidents, policyResidents, true);
				writeModeDetails(details, run, baseline, policy, baselineTrips,
					readObservedTrips(input.resolve(run), policyResidents), ages, baselineResidents);
			}
		}
		System.out.println("A4 route comparison written to " + output.toAbsolutePath());
		System.out.println("Central bridge comparison written to " + centralOutput.toAbsolutePath());
	}

	private static Set<String> readResidents(Path folder) throws IOException {
		Set<String> residents = new HashSet<>();
		Path file = folder.resolve("dresden-v1.1-1pct.output_persons.csv.zst");
		var format = CSVFormat.DEFAULT.builder().setDelimiter(';')
			.setHeader().setSkipHeaderRecord(true).build();
		try (var input = new ZstdInputStream(Files.newInputStream(file));
			 var reader = new java.io.InputStreamReader(input, java.nio.charset.StandardCharsets.UTF_8);
			 var records = format.parse(reader)) {
			for (var row : records) {
				if ("person".equals(row.get("subpopulation"))) residents.add(row.get("person"));
			}
		}
		if (residents.isEmpty()) throw new IOException("No person subpopulation found in " + file);
		return residents;
	}

	private static boolean centralBridge(Trip trip, boolean carola) {
		return carola ? trip.route().carola() : trip.route().marien();
	}

	// Fixed baseline bridge-using car legs. Multiple bridge segments count once per leg.
	// Exact driver and OD matching is accepted only when unique in BOTH scenarios.
	// Missing car matches do not prove a mode shift. Other unrecognized bridges remain unclassified.
	private static void compareCentral(CSVPrinter csv, String scenario,
									   Map<OD, List<Trip>> base, Map<OD, List<Trip>> policy,
									   Set<String> baselineResidents, Set<String> policyResidents, boolean carola) throws IOException {
		int total = 0, outside = 0, retained = 0, other = 0, a4 = 0,
			multiple = 0, unclassified = 0, unmatched = 0;
		Set<String> people = new HashSet<>();

		for (var entry : base.entrySet()) {
			String person = entry.getKey().person();
			if (!baselineResidents.contains(person)) continue;
			var before = entry.getValue();
			var after = policy.get(entry.getKey());
			for (Trip trip : before) {
				if (!centralBridge(trip, carola)) continue;
				total++;
				people.add(person);
				if (trip.outside()) outside++;

				if (!policyResidents.contains(person) || before.size() != 1
					|| after == null || after.size() != 1) {
					unmatched++;
					continue;
				}
				Trip next = after.getFirst();
				if (centralBridge(next, carola)) {
					retained++;
					continue;
				}
				boolean otherCentral = centralBridge(next, !carola);
				boolean usesA4 = next.route().ne() || next.route().sw();
				if (otherCentral && usesA4) multiple++;
				else if (otherCentral) other++;
				else if (usesA4) a4++;
				else unclassified++;
			}
		}
		if (total != retained + other + a4 + multiple + unclassified + unmatched) {
			throw new IllegalStateException("Central bridge categories do not add up");
		}
		csv.printRecord(scenario, carola ? "Carolabruecke" : "Marienbruecke", total,
			people.size(), outside, retained, other, a4, multiple, unclassified, unmatched,
			"baseline_person_car_legs");
	}


	// Executed activity-to-activity trips include access and egress legs.
	record Observed(String person, int number, String mode, String origin, String destination,
					double sx, double sy, double ex, double ey, double departure,
					double travel, double waitSeconds, double distance) {}

	private static double seconds(String value) {
		String[] parts = value.split(":");
		if (parts.length == 1) return Double.parseDouble(value);
		return Double.parseDouble(parts[0]) * 3600 + Double.parseDouble(parts[1]) * 60
			+ Double.parseDouble(parts[2]);
	}

	private static Map<String, List<Observed>> readObservedTrips(Path folder, Set<String> persons)
		throws IOException {
		var result = new HashMap<String, List<Observed>>();
		var format = CSVFormat.DEFAULT.builder().setDelimiter(';').setHeader()
			.setSkipHeaderRecord(true).build();
		try (var input = new ZstdInputStream(Files.newInputStream(
			folder.resolve("dresden-v1.1-1pct.output_trips.csv.zst")));
			 var reader = new java.io.InputStreamReader(input, java.nio.charset.StandardCharsets.UTF_8);
			 var rows = format.parse(reader)) {
			for (var r : rows) {
				String person = r.get("person");
				if (!persons.contains(person)) continue;
				result.computeIfAbsent(person, k -> new ArrayList<>()).add(new Observed(person,
					Integer.parseInt(r.get("trip_number")), r.get("main_mode"),
					r.get("start_activity_type"), r.get("end_activity_type"),
					Double.parseDouble(r.get("start_x")), Double.parseDouble(r.get("start_y")),
					Double.parseDouble(r.get("end_x")), Double.parseDouble(r.get("end_y")),
					seconds(r.get("dep_time")), seconds(r.get("trav_time")),
					seconds(r.get("wait_time")), Double.parseDouble(r.get("traveled_distance"))));
			}
		}
		return result;
	}

	private static Map<String, String> readAges(Path folder) throws IOException {
		var result = new HashMap<String, String>();
		var format = CSVFormat.DEFAULT.builder().setDelimiter(';').setHeader()
			.setSkipHeaderRecord(true).build();
		try (var input = new ZstdInputStream(Files.newInputStream(
			folder.resolve("dresden-v1.1-1pct.output_persons.csv.zst")));
			 var reader = new java.io.InputStreamReader(input, java.nio.charset.StandardCharsets.UTF_8);
			 var rows = format.parse(reader)) {
			for (var r : rows) {
				String age = r.isMapped("SNZ_age") ? r.get("SNZ_age") : "";
				if (age.isBlank() && r.isMapped("age")) age = r.get("age");
				result.put(r.get("person"), age);
			}
		}
		return result;
	}

	private static boolean sameActivities(Observed a, Observed b) {
		return a.origin().equals(b.origin()) && a.destination().equals(b.destination())
			&& Math.hypot(a.sx() - b.sx(), a.sy() - b.sy()) <= 1
			&& Math.hypot(a.ex() - b.ex(), a.ey() - b.ey()) <= 1;
	}

	// Time containment avoids requiring identical road links after a mode change.
	// CSV departure and duration values are rounded to seconds, hence the one-second tolerance.
	private static boolean contains(Observed trip, Trip leg) {
		return leg.departure() >= trip.departure() - 1
			&& leg.arrival() <= trip.departure() + trip.travel() + 1;
	}

	private static String routeChoice(List<Trip> legs, Observed trip, boolean carola) {
		if (!"car".equals(trip.mode())) return "not_car";
		boolean original = false, other = false, a4 = false, found = false;
		for (Trip leg : legs) if (contains(trip, leg)) {
			found = true;
			original |= centralBridge(leg, carola);
			other |= centralBridge(leg, !carola);
			a4 |= leg.route().ne() || leg.route().sw();
		}
		if (!found) return "car_route_not_matched";
		if (original) return "original_bridge";
		if (other && a4) return "other_central_and_a4";
		if (other) return "other_central_bridge";
		return a4 ? "a4_bridge" : "no_recognized_bridge";
	}

	private static Map<String, List<Trip>> byPerson(Map<OD, List<Trip>> routes) {
		var result = new HashMap<String, List<Trip>>();
		routes.forEach((od, legs) -> result.computeIfAbsent(od.person(), k -> new ArrayList<>()).addAll(legs));
		return result;
	}

	// Keep every baseline bridge leg visible, including failures to attribute it to a full trip.
	// Rows with matched status count full trips; several car legs within one trip count only once.
	// Bridge cohorts overlap. Travel-time differences describe outcomes, not individual motives.
	private static void writeModeDetails(CSVPrinter csv, String run,
										 Map<OD, List<Trip>> baselineRoutes, Map<OD, List<Trip>> policyRoutes,
										 Map<String, List<Observed>> baselineTrips, Map<String, List<Observed>> policyTrips,
										 Map<String, String> ages, Set<String> baselineResidents) throws IOException {
		var before = byPerson(baselineRoutes);
		var after = byPerson(policyRoutes);
		for (var entry : before.entrySet()) {
			String person = entry.getKey();
			if (!baselineResidents.contains(person)) continue;
			var trips = baselineTrips.getOrDefault(person, List.of());
			var nextTrips = policyTrips.getOrDefault(person, List.of());
			for (boolean carola : new boolean[]{false, true}) {
				var seen = new HashSet<Integer>();
				String bridgeName = carola ? "Carolabruecke" : "Marienbruecke";
				for (Trip leg : entry.getValue()) {
					if (!centralBridge(leg, carola)) continue;
					var candidates = trips.stream().filter(t -> contains(t, leg)).toList();
					if (candidates.size() != 1 || !"car".equals(candidates.getFirst().mode())) {
						csv.printRecord(run, bridgeName, person, ages.getOrDefault(person, ""), "",
							"", "car", "", "baseline_leg_not_uniquely_attributed", "",
							"", "", "", "", "", "", "", "");
						continue;
					}
					Observed old = candidates.getFirst();
					if (!seen.add(old.number())) continue;
					var matches = nextTrips.stream().filter(t -> t.number() == old.number()
						&& sameActivities(old, t)).toList();
					Observed now = matches.size() == 1 && trips.size() == nextTrips.size()
						? matches.getFirst() : null;
					csv.printRecord(run, bridgeName, person, ages.getOrDefault(person, ""), old.number(),
						old.destination(), old.mode(), now == null ? "" : now.mode(),
						now == null ? "policy_trip_unmatched_or_changed_activities" : "matched",
						now == null ? "" : routeChoice(after.getOrDefault(person, List.of()), now, carola),
						old.travel(), now == null ? "" : now.travel(),
						now == null ? "" : now.travel() - old.travel(), old.waitSeconds(),
						now == null ? "" : now.waitSeconds(), old.distance(),
						now == null ? "" : now.distance(), now == null ? "" : now.distance() - old.distance());
				}
			}
		}
	}

	private static Path events(Path folder) {
		return folder.resolve("dresden-v1.1-1pct.output_events.xml.zst");
	}
}
