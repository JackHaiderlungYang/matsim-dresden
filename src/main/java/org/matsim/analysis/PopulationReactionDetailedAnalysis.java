package org.matsim.analysis;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.Scenario;
import org.matsim.api.core.v01.population.Activity;
import org.matsim.api.core.v01.population.Leg;
import org.matsim.api.core.v01.population.Person;
import org.matsim.api.core.v01.population.Plan;
import org.matsim.core.config.ConfigUtils;
import org.matsim.core.utils.gis.ShapeFileReader;
import org.matsim.core.utils.io.IOUtils;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.matsim.core.population.io.PopulationReader;
import org.matsim.core.router.TripStructureUtils;
import org.matsim.core.scenario.ScenarioUtils;
import org.matsim.core.utils.geometry.CoordUtils;
import org.matsim.core.utils.geometry.CoordinateTransformation;
import org.matsim.core.utils.geometry.transformations.TransformationFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Compares baseline-fixed Dresden residents separately for 500 and 100 iterations.
 * Trip counts and activity endpoints must agree before a pair is included.
 * The detailed CSV records the paired main modes and baseline purpose and beeline distance.
 * Summary rows report matched trip counts and unique people by area or demographic group.
 */
public final class PopulationReactionDetailedAnalysis {

	private static final double MIN_LAT = 51.049;
	private static final double MAX_LAT = 51.064;
	private static final double MIN_LON = 13.724;
	private static final double MAX_LON = 13.748;

	private static final CoordinateTransformation WGS84_TO_NETWORK =
		TransformationFactory.getCoordinateTransformation(
			TransformationFactory.WGS84,
			"EPSG:25832"
		);

	private static final Coord SOUTH_WEST =
		WGS84_TO_NETWORK.transform(new Coord(MIN_LON, MIN_LAT));

	private static final Coord NORTH_EAST =
		WGS84_TO_NETWORK.transform(new Coord(MAX_LON, MAX_LAT));

	private static final double MIN_X =
		Math.min(SOUTH_WEST.getX(), NORTH_EAST.getX());

	private static final double MAX_X =
		Math.max(SOUTH_WEST.getX(), NORTH_EAST.getX());

	private static final double MIN_Y =
		Math.min(SOUTH_WEST.getY(), NORTH_EAST.getY());

	private static final double MAX_Y =
		Math.max(SOUTH_WEST.getY(), NORTH_EAST.getY());

	private static final Path BASELINE_PLANS = Path.of(
		"output", "baseline-500",
		"dresden-v1.1-1pct.output_plans.xml.zst"
	);

	private static final Map<String, Path> POLICY_PLANS =
		new LinkedHashMap<>();

	static {
		POLICY_PLANS.put(
			"speed30",
			Path.of(
				"output", "speed30-zone-500",
				"dresden-v1.1-1pct.output_plans.xml.zst"
			)
		);

		POLICY_PLANS.put(
			"roadpricing",
			Path.of(
				"output", "roadpricing-500",
				"dresden-v1.1-1pct.output_plans.xml.zst"
			)
		);

		POLICY_PLANS.put(
			"pt_frequency",
			Path.of(
				"output", "pt-frequency-500",
				"dresden-v1.1-1pct.output_plans.xml.zst"
			)
		);

		POLICY_PLANS.put(
			"pt_frequency_3_and_62",
			Path.of(
				"output", "pt-frequency-3-and-62-500",
				"dresden-v1.1-1pct.output_plans.xml.zst"
			)
		);
	}

	private static final Path OUTPUT_CSV = Path.of(
		"output", "analysis", "500",
		"population-reaction-detailed.csv"
	);

	private PopulationReactionDetailedAnalysis() {
	}

	public static void main(String[] args) throws IOException {

		boolean extreme = args.length > 0 && "--extreme-details".equals(args[0]);
		if (args.length > 0 && args[0].startsWith("--") && !extreme) {
			throw new IllegalArgumentException("Supported flag: --extreme-details");
		}
		Path directory = extreme
			? (args.length > 1 ? Path.of(args[1]) : Path.of("output", "analysis", "extreme-100"))
			: (args.length == 0 ? OUTPUT_CSV.getParent() : Path.of(args[0]));
		Path detailedOutput = directory.resolve(OUTPUT_CSV.getFileName());
		Path baselineFile = extreme
			? Path.of("output", "baseline-100", BASELINE_PLANS.getFileName().toString())
			: BASELINE_PLANS;
		Map<String, Path> policies = new LinkedHashMap<>(POLICY_PLANS);
		if (extreme) {
			policies.clear();
			{
				policies.put("speed_extreme_100", Path.of("output", "speed-extreme-100-retry",
					BASELINE_PLANS.getFileName().toString()));
				policies.put("roadpricing_extreme_100", Path.of("output", "roadpricing-extreme-100",
					BASELINE_PLANS.getFileName().toString()));
			}
			policies.put("pt_frequency_extreme_100", Path.of("output", "pt-frequency-extreme-100",
				BASELINE_PLANS.getFileName().toString()));
		}
		System.out.println("MATCHING SCOPE: subpopulation=person; "
			+ (extreme ? "100-iteration Dresden residents; Calibration home filter" : "500-iteration Dresden residents; Calibration home filter"));
		System.out.println("MATCHING OUTPUT: " + directory.toAbsolutePath());
		// Both branches use baseline-fixed residents and their own baseline output.
		Map<String, Map<String, String>> residents = readResidentData(baselineFile.getParent());
		Scenario baselineScenario = readPopulation(baselineFile);

		Files.createDirectories(detailedOutput.toAbsolutePath().getParent());

		try (BufferedWriter writer = Files.newBufferedWriter(detailedOutput);
			 var audit = new CSVPrinter(Files.newBufferedWriter(detailedOutput.resolveSibling(
				 "population-reaction-matching-check.csv")), CSVFormat.DEFAULT)) {
			audit.printRecord("policy", "person_id", "group", "status", "baseline_trips",
				"policy_trips", "included_pairs", "excluded_baseline_trips", "excluded_policy_trips");

			writer.write(
				"person_id,age,sex,income_eur,group,policy,trip_index,purpose,destination_activity_type,"
					+ "baseline_mode,policy_mode,mode_changed,"
					+ "beeline_distance_km,economic_status,employment"
			);
			writer.newLine();

			for (Map.Entry<String, Path> policy :
				policies.entrySet()) {

				Scenario policyScenario =
					readPopulation(policy.getValue());

				comparePolicy(
					writer,
					policy.getKey(),
					baselineScenario,
					policyScenario, audit, residents
				);
			}
		}

		if (extreme) writeModeTransitions(detailedOutput);
		else writePolicyResults(detailedOutput);
		checkCalibrationTotals(detailedOutput, policies, baselineFile.getParent());

		System.out.println(
			"Detailed population-reaction analysis written to: "
				+ detailedOutput.toAbsolutePath()
		);
	}



	/**
	 * Aggregates matched trips by main-mode pair, age band and destination purpose.
	 * Sample counts are also expanded from 1% to 100%.
	 * Unmatched trips remain in the separate matching audit; this table cannot explain motives.
	 * Rows with age_band=all and purpose=all are totals. Other rows are a separate age-purpose
	 * breakdown of the same trips. Never sum the totals together with the breakdown.
	 */
	private static void writeModeTransitions(Path detailedOutput) throws IOException {
		Map<List<String>, Long> counts = new LinkedHashMap<>();
		// Each policy has its own totals: pairs, baseline car, policy car, entries, exits.
		Map<String, long[]> balances = new LinkedHashMap<>();
		var format = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build();
		try (var reader = Files.newBufferedReader(detailedOutput); var rows = format.parse(reader)) {
			for (var row : rows) {
				String policy = row.get("policy");
				String before = row.get("baseline_mode");
				String after = row.get("policy_mode");
				String age = demographicBand(row.get("age"), new int[]{18, 30, 45, 65},
					"under_18", "18_29", "30_44", "45_64", "65_plus");
				for (var key : List.of(List.of(policy, "all", "all", before, after),
					List.of(policy, age, row.get("purpose"), before, after))) {
					counts.merge(key, 1L, Long::sum);
				}
				long[] balance = balances.computeIfAbsent(policy, key -> new long[5]);
				balance[0]++;
				if ("car".equals(before)) balance[1]++;
				if ("car".equals(after)) balance[2]++;
				if (!"car".equals(before) && "car".equals(after)) balance[3]++;
				if ("car".equals(before) && !"car".equals(after)) balance[4]++;
			}
		}
		try (var csv = new CSVPrinter(Files.newBufferedWriter(detailedOutput.resolveSibling(
			"mode-transitions.csv")), CSVFormat.DEFAULT)) {
			csv.printRecord("policy", "age_band", "purpose", "baseline_mode", "policy_mode",
				"matched_trips_sample", "matched_trips_scaled_100pct");
			for (var row : counts.entrySet()) {
				var k = row.getKey();
				csv.printRecord(k.get(0), k.get(1), k.get(2), k.get(3), k.get(4),
					row.getValue(), row.getValue() * 100);
			}
		}
		try (var csv = new CSVPrinter(Files.newBufferedWriter(detailedOutput.resolveSibling(
			"car-balance-check.csv")), CSVFormat.DEFAULT)) {
			csv.printRecord("policy", "matched_trips_sample", "baseline_car_matched_sample",
				"policy_car_matched_sample", "entries_to_car_sample", "exits_from_car_sample",
				"net_car_change_matched_sample", "net_car_change_matched_scaled_100pct", "balance_consistent");
			for (var entry : balances.entrySet()) {
				long[] v = entry.getValue();
				csv.printRecord(entry.getKey(), v[0], v[1], v[2], v[3], v[4], v[3] - v[4],
					(v[3] - v[4]) * 100, v[3] - v[4] == v[2] - v[1]);
			}
		}
	}


	private static String demographicBand(String value, int[] limits, String... labels) {
		double number;
		try {
			number = Double.parseDouble(value);
		} catch (NumberFormatException e) {
			return "unknown";
		}
		if (!Double.isFinite(number)) {
			return "unknown";
		}
		for (int i = 0; i < limits.length; i++) {
			if (number < limits[i]) {
				return labels[i];
			}
		}
		return labels[limits.length];
	}


	private static final List<String> MODES = List.of("car", "pt", "bike", "ride", "walk");

	/** All presentation summaries use the same matched trips and explicit scope. */
	private static void writePolicyResults(Path detailedOutput) throws IOException {
		Map<List<String>, ResultStatistics> comparisons = new LinkedHashMap<>();
		Map<List<String>, ResultStatistics> reactions = new LinkedHashMap<>();
		Map<List<String>, ResultStatistics> transitions = new LinkedHashMap<>();
		Map<List<String>, ResultStatistics> cross = new LinkedHashMap<>();
		var format = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build();
		try (var reader = Files.newBufferedReader(detailedOutput); var rows = format.parse(reader)) {
			for (var row : rows) {
				String policy = row.get("policy"), person = row.get("person_id");
				String before = row.get("baseline_mode"), after = row.get("policy_mode");
				String age = residentBand(row.get("age"), new int[]{12, 18, 25, 35, 66},
					"0_11", "12_17", "18_24", "25_34", "35_65", "66_plus");
				String purpose = row.get("purpose");
				// One primary population for every regular-policy summary.
				for (String scope : List.of("dresden_residents")) {
					comparisons.computeIfAbsent(List.of(policy, scope), k -> new ResultStatistics()).add(person, before, after);
					for (var key : List.of(List.of(policy, scope, "age", age),
						List.of(policy, scope, "purpose", purpose),
						List.of(policy, scope, "sex", category(row.get("sex"))),
						List.of(policy, scope, "income", residentBand(row.get("income_eur"),
							new int[]{250,500,750,1000,1250,1500,1750,2000,2500,3000,3500},
							"0_249","250_499","500_749","750_999","1000_1249","1250_1499",
							"1500_1749","1750_1999","2000_2499","2500_2999","3000_3499","3500_plus")),
						List.of(policy, scope, "economic_status", category(row.get("economic_status"))),
						List.of(policy, scope, "employment", category(row.get("employment"))))) {
						reactions.computeIfAbsent(key, k -> new ResultStatistics()).add(person, before, after);
					}
					transitions.computeIfAbsent(List.of(policy, scope, before, after),
						k -> new ResultStatistics()).add(person, before, after);
					cross.computeIfAbsent(List.of(policy, scope, age, purpose, before, after),
						k -> new ResultStatistics()).add(person, before, after);
				}
			}
		}
		Path directory = detailedOutput.getParent();
		try (var csv = new CSVPrinter(Files.newBufferedWriter(directory.resolve("policy-comparison.csv")), CSVFormat.DEFAULT)) {
			var header = new java.util.ArrayList<String>(List.of("policy", "scope", "sample_fraction",
				"matched_persons_sample", "matched_persons_scaled_100pct", "matched_trips_sample", "matched_trips_scaled_100pct"));
			for (String mode : MODES) header.addAll(List.of("baseline_"+mode+"_sample", "policy_"+mode+"_sample",
				"baseline_"+mode+"_scaled_100pct", "policy_"+mode+"_scaled_100pct",
				"baseline_"+mode+"_share_pct", "policy_"+mode+"_share_pct", mode+"_share_change_pp"));
			csv.printRecord(header);
			for (var entry : comparisons.entrySet()) {
				var k = entry.getKey(); var v = entry.getValue();
				var values = new java.util.ArrayList<Object>(List.of(k.get(0), k.get(1), 0.01,
					v.persons.size(), v.persons.size()*100L, v.trips, v.trips*100));
				for (int i=0;i<MODES.size();i++) values.addAll(List.of(v.before[i],v.after[i],v.before[i]*100,v.after[i]*100,
					percent(v.before[i],v.trips),percent(v.after[i],v.trips),percent(v.after[i]-v.before[i],v.trips)));
				csv.printRecord(values);
			}
		}
		try (var csv = new CSVPrinter(Files.newBufferedWriter(directory.resolve("who-reacts.csv")), CSVFormat.DEFAULT)) {
			csv.printRecord("policy","scope","dimension","category","matched_persons_sample","matched_trips_sample",
				"changed_persons_sample","changed_trips_sample","changed_person_rate_pct","changed_trip_rate_pct",
				"baseline_car_trips_sample","entries_to_car_sample","exits_from_car_sample","net_car_change_sample",
				"car_exit_rate_pct_of_baseline_car_trips","matched_persons_scaled_100pct","matched_trips_scaled_100pct",
				"changed_persons_scaled_100pct","changed_trips_scaled_100pct","entries_to_car_scaled_100pct",
				"exits_from_car_scaled_100pct","net_car_change_scaled_100pct");
			for (var entry : reactions.entrySet()) {
				var k=entry.getKey(); var v=entry.getValue();
				csv.printRecord(k.get(0),k.get(1),k.get(2),k.get(3),v.persons.size(),v.trips,v.changedPersons.size(),v.changed,
					percent(v.changedPersons.size(),v.persons.size()),percent(v.changed,v.trips),v.before[0],v.entries,v.exits,
					v.entries-v.exits,percent(v.exits,v.before[0]),v.persons.size()*100L,v.trips*100,v.changedPersons.size()*100L,
					v.changed*100,v.entries*100,v.exits*100,(v.entries-v.exits)*100);
			}
		}
		try (var csv = new CSVPrinter(Files.newBufferedWriter(directory.resolve("mode-transitions.csv")), CSVFormat.DEFAULT)) {
			csv.printRecord("policy","scope","baseline_mode","policy_mode","trips_sample","persons_sample","trips_scaled_100pct","persons_scaled_100pct");
			for (var entry:transitions.entrySet()) {
				var k=entry.getKey(); var v=entry.getValue();
				csv.printRecord(k.get(0),k.get(1),k.get(2),k.get(3),v.trips,v.persons.size(),v.trips*100,v.persons.size()*100L);
			}
		}
		try (var csv = new CSVPrinter(Files.newBufferedWriter(directory.resolve("age-purpose-transitions.csv")), CSVFormat.DEFAULT)) {
			csv.printRecord("policy","scope","age_band","purpose","baseline_mode","policy_mode",
				"trips_sample","persons_sample","trips_scaled_100pct","persons_scaled_100pct");
			for (var entry:cross.entrySet()) {
				var k=entry.getKey(); var v=entry.getValue();
				csv.printRecord(k.get(0),k.get(1),k.get(2),k.get(3),k.get(4),k.get(5),v.trips,v.persons.size(),v.trips*100,v.persons.size()*100L);
			}
		}
		try (var csv = new CSVPrinter(Files.newBufferedWriter(directory.resolve("car-balance-check.csv")), CSVFormat.DEFAULT)) {
			csv.printRecord("policy","scope","matched_trips_sample","baseline_car_matched_sample","policy_car_matched_sample",
				"entries_to_car_sample","exits_from_car_sample","net_car_change_matched_sample","balance_consistent");
			for (var entry:comparisons.entrySet()) {
				var k=entry.getKey(); var v=entry.getValue();
				csv.printRecord(k.get(0),k.get(1),v.trips,v.before[0],v.after[0],v.entries,v.exits,v.entries-v.exits,
					v.entries-v.exits==v.after[0]-v.before[0]);
			}
		}
		Files.writeString(directory.resolve("README_RESULTS.txt"),
			"500 iterations; main scope=dresden_residents; subpopulation=person.\n"
				+ "The baseline output_persons.csv home_x/home_y and the Calibration boundary define a fixed resident cohort.\n"
				+ "The shape and home coordinates use EPSG:25832. The central policy rectangle is NOT the resident boundary.\n"
				+ "To match TripAnalysis, records with both home coordinates missing are retained and explicitly flagged in the audit.\n"
				+ "Every summary uses the same matched resident trips; no all_person or activity-inside summary is mixed in.\n"
				+ "SNZ_age supplies age. Income uses the exported income field, not total household income.\n"
				+ "Missing demographics are labelled unknown, never zero or inferred from another attribute.\n"
				+ "Age intervals: [0,12), [12,18), [18,25), [25,35), [35,66), [66,infinity).\n"
				+ "Negative or non-numeric demographic values are unknown. Employment/economic status may be unavailable.\n"
				+ "Sample counts refer to 1%; scaled_100pct counts multiply by 100. Rates do not scale.\n"
				+ "Persons are unique within each row; do not sum person counts across purposes or mode pairs.\n"
				+ "Car net change = trips switching TO car minus trips switching FROM car.\n"
				+ "calibration-check.csv compares matched baseline/policy counts with each run's existing Calibration mode_share.csv.\n"
				+ "A mismatch stops the program: inspect selection, matching and mode definitions before using the results.\n"
				+ "The 100-iteration analysis uses the same resident filter in its separate folder. Bridge/residential-traffic analyses are unchanged.\n");
	}


	/** Uses the same exported home coordinates and shape as Trips (Calibration). */
	static Map<String, Map<String, String>> readResidentData(Path root) throws IOException {
		Path persons = root.resolve("dresden-v1.1-1pct.output_persons.csv.zst");
		Path shape = root.resolve("analysis/resources-calibration/v1.1_vvo_tarifzone_10_dresden_utm32n.shp");
		for (String suffix : List.of("shp", "shx", "dbf", "prj")) {
			Path file = shape.resolveSibling(shape.getFileName().toString().replace(".shp", "." + suffix));
			if (!Files.isRegularFile(file)) throw new IOException("Calibration boundary file missing: " + file);
		}
		var geometries = new java.util.ArrayList<Geometry>();
		for (var feature : ShapeFileReader.getAllFeatures(shape.toString())) {
			geometries.add((Geometry) feature.getDefaultGeometry());
		}
		if (geometries.isEmpty()) throw new IOException("Calibration boundary contains no features.");
		GeometryFactory factory = new GeometryFactory();
		Geometry area = factory.buildGeometry(geometries).union();
		Map<String, Map<String, String>> result = new LinkedHashMap<>();
		var format = CSVFormat.DEFAULT.builder().setDelimiter(';').setHeader().setSkipHeaderRecord(true).build();
		try (var reader = IOUtils.getBufferedReader(persons.toString()); var rows = format.parse(reader)) {
			if (!rows.getHeaderNames().containsAll(List.of("person", "subpopulation", "home_x", "home_y"))) {
				throw new IOException("Expected person/subpopulation/home_x/home_y columns in " + persons);
			}
			for (var row : rows) {
				if (!"person".equals(row.get("subpopulation"))) continue;
				Map<String, String> values = new LinkedHashMap<>(row.toMap());
				double x = homeCoordinate(row.get("home_x")), y = homeCoordinate(row.get("home_y"));
				boolean missing = Double.isNaN(x) && Double.isNaN(y);
				boolean inside = Double.isFinite(x) && Double.isFinite(y)
					&& area.contains(factory.createPoint(new Coordinate(x, y)));
				values.put("__eligible", Boolean.toString(inside || missing));
				values.put("__home_filter", inside ? "home_inside"
					: missing ? "missing_home_kept_like_calibration" : "home_outside_or_invalid");
				if (result.put(row.get("person"), values) != null) {
					throw new IOException("Duplicate person in " + persons);
				}
			}
		}
		long eligible = result.values().stream().filter(v -> "true".equals(v.get("__eligible"))).count();
		System.out.println("CALIBRATION PERSONS: " + eligible + " of " + result.size() + "; boundary: " + shape);
		return result;
	}

	private static double homeCoordinate(String value) throws IOException {
		if (value.isBlank() || "NaN".equalsIgnoreCase(value)) return Double.NaN;
		try { return Double.parseDouble(value); }
		catch (NumberFormatException e) { throw new IOException("Invalid home coordinate: " + value, e); }
	}

	private static String residentValue(Map<String, String> values, String... names) {
		for (String name : names) {
			String value = values.get(name);
			if (value != null && !value.isBlank() && !"NaN".equalsIgnoreCase(value)) return value;
		}
		return "";
	}

	private static String residentBand(String value, int[] limits, String... labels) {
		try {
			if (Double.parseDouble(value) < 0) return "unknown";
		} catch (NumberFormatException e) {
			return "unknown";
		}
		return demographicBand(value, limits, labels);
	}

	private static String category(String value) {
		return value.isBlank() || "NaN".equalsIgnoreCase(value) ? "unknown" : value;
	}

	/** Compares actual counts, not a hard-coded target of 17,339 trips. */
	private static void checkCalibrationTotals(Path detailed, Map<String, Path> policies, Path baselineRoot) throws IOException {
		Map<List<String>, long[]> counts = new LinkedHashMap<>();
		var format = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build();
		try (var reader = Files.newBufferedReader(detailed); var rows = format.parse(reader)) {
			for (var row : rows) {
				for (String side : List.of("baseline", "policy")) {
					long[] values = counts.computeIfAbsent(List.of(row.get("policy"), side), k -> new long[5]);
					int mode = MODES.indexOf(row.get(side + "_mode"));
					if (mode < 0) throw new IOException("Unknown mode in detailed results.");
					values[mode]++;
				}
			}
		}
		boolean matches = true;
		try (var csv = new CSVPrinter(Files.newBufferedWriter(detailed.resolveSibling("calibration-check.csv")), CSVFormat.DEFAULT)) {
			csv.printRecord("policy", "side", "mode", "matched_trips_sample", "calibration_trips_sample", "difference", "consistent", "reference_file");
			for (var policy : policies.entrySet()) {
				for (String side : List.of("baseline", "policy")) {
					Path run = "baseline".equals(side) ? baselineRoot : policy.getValue().getParent();
					Path reference = run.resolve("analysis/population-calibration/mode_share.csv");
					double[] expected = new double[5];
					try (var reader = Files.newBufferedReader(reference); var rows = format.parse(reader)) {
						for (var row : rows) {
							int i = MODES.indexOf(row.get("main_mode"));
							if (i < 0) throw new IOException("Unexpected Calibration mode: " + row.get("main_mode"));
							expected[i] += Double.parseDouble(row.get("Count [trip_id]"));
						}
					}
					long[] actual = counts.getOrDefault(List.of(policy.getKey(), side), new long[5]);
					long actualTotal = 0; double expectedTotal = 0;
					for (int i = 0; i < 5; i++) {
						boolean ok = Math.abs(actual[i] - expected[i]) < 0.000001;
						matches &= ok; actualTotal += actual[i]; expectedTotal += expected[i];
						csv.printRecord(policy.getKey(), side, MODES.get(i), actual[i], expected[i], actual[i] - expected[i], ok, reference);
					}
					csv.printRecord(policy.getKey(), side, "all", actualTotal, expectedTotal,
						actualTotal - expectedTotal, Math.abs(actualTotal - expectedTotal) < 0.000001, reference);
				}
			}
		}
		if (!matches) throw new IOException("Resident results differ from Calibration. Do not use the tables yet; see calibration-check.csv and matching-check.csv.");
		System.out.println("CALIBRATION CHECK PASSED: all five mode counts match each run's Calibration output.");
	}

	private static String percent(long count, long total) {
		return total==0 ? "" : String.format(Locale.ROOT,"%.6f",100.0*count/total);
	}

	private static final class ResultStatistics {
		private long trips, changed, entries, exits;
		private final long[] before = new long[5], after = new long[5];
		private final Set<String> persons = new HashSet<>(), changedPersons = new HashSet<>();
		private void add(String person, String from, String to) {
			int b=MODES.indexOf(from), a=MODES.indexOf(to);
			if (b<0 || a<0) throw new IllegalArgumentException("Unknown main mode: "+from+" -> "+to);
			trips++; persons.add(person); before[b]++; after[a]++;
			if (!from.equals(to)) {changed++;changedPersons.add(person);}
			if (b!=0 && a==0) entries++;
			if (b==0 && a!=0) exits++;
		}
	}


	private static Scenario readPopulation(Path plansFile) {

		if (!Files.exists(plansFile)) {
			throw new IllegalArgumentException(
				"Plans file not found: "
					+ plansFile.toAbsolutePath()
			);
		}

		System.out.println("INPUT PLANS: " + plansFile.toAbsolutePath());
		Scenario scenario =
			ScenarioUtils.createScenario(
				ConfigUtils.createConfig()
			);

		new PopulationReader(scenario).readFile(
			plansFile.toString()
		);

		return scenario;
	}

	private static void comparePolicy(
		BufferedWriter writer,
		String policyName,
		Scenario baselineScenario,
		Scenario policyScenario, CSVPrinter audit, Map<String, Map<String, String>> residents
	) throws IOException {

		for (Person baselinePerson :
			baselineScenario.getPopulation()
				.getPersons().values()) {

			if (!"person".equals(baselinePerson.getAttributes().getAttribute("subpopulation"))) {
				continue;
			}

			Map<String, String> resident = residents == null ? null
				: residents.get(baselinePerson.getId().toString());
			if (residents != null && (resident == null || !"true".equals(resident.get("__eligible")))) {
				Plan plan = baselinePerson.getSelectedPlan();
				int count = plan == null ? 0 : TripStructureUtils.getTrips(plan).size();
				audit.printRecord(policyName, baselinePerson.getId(), "not_selected",
					resident == null ? "not_in_persons_csv" : resident.get("__home_filter"),
					count, "", 0, count, "");
				continue;
			}
			Person policyPerson =
				policyScenario.getPopulation()
					.getPersons()
					.get(baselinePerson.getId());

			Plan selected = baselinePerson.getSelectedPlan();
			String auditGroup = residents != null ? "dresden_residents"
				: (selected != null && hasActivityInsidePolicyArea(selected) ? "affected" : "outside");
			int beforeCount = selected == null ? 0 : TripStructureUtils.getTrips(selected).size();
			if (policyPerson == null || selected == null || policyPerson.getSelectedPlan() == null
				|| !"person".equals(policyPerson.getAttributes().getAttribute("subpopulation"))) {
				audit.printRecord(policyName, baselinePerson.getId(), auditGroup,
					"missing_plan_or_person_subpopulation", beforeCount, "", 0, beforeCount, "");
				continue;
			}

			Plan baselinePlan =
				baselinePerson.getSelectedPlan();

			Plan policyPlan =
				policyPerson.getSelectedPlan();

			/*
			 * The group is defined using the baseline plan.
			 * Therefore, the same people remain in the same group
			 * in every policy comparison.
			 */
			String group =
				residents != null ? "dresden_residents"
					: (hasActivityInsidePolicyArea(baselinePlan) ? "affected" : "outside");

			List<TripStructureUtils.Trip> baselineTrips =
				TripStructureUtils.getTrips(baselinePlan);

			List<TripStructureUtils.Trip> policyTrips =
				TripStructureUtils.getTrips(policyPlan);

			// Do not shift trip indices when one plan has added or removed activities.
			if (baselineTrips.size() != policyTrips.size()) {
				audit.printRecord(policyName, baselinePerson.getId(), group, "different_trip_counts",
					baselineTrips.size(), policyTrips.size(), 0, baselineTrips.size(), policyTrips.size());
				continue;
			}
			int comparableTrips = baselineTrips.size();
			int included = 0;

			for (int index = 0;
				 index < comparableTrips;
				 index++) {

				TripStructureUtils.Trip baselineTrip =
					baselineTrips.get(index);

				TripStructureUtils.Trip policyTrip =
					policyTrips.get(index);

				if (!sameActivity(baselineTrip.getOriginActivity(), policyTrip.getOriginActivity())
					|| !sameActivity(baselineTrip.getDestinationActivity(), policyTrip.getDestinationActivity())) {
					continue;
				}
				included++;

				String baselineMode =
					identifyMainMode(
						baselineTrip.getLegsOnly()
					);

				String policyMode =
					identifyMainMode(
						policyTrip.getLegsOnly()
					);

				String purpose =
					normalizePurpose(
						baselineTrip
							.getDestinationActivity()
							.getType()
					);

				double distanceKm =
					calculateBeelineDistanceKm(
						baselineTrip
					);

				writer.write(String.join(",",
					csv(baselinePerson.getId().toString()),
					resident == null ? attribute(baselinePerson, "SNZ_age", "age")
						: csv(residentValue(resident, "SNZ_age", "age")),
					resident == null ? attribute(baselinePerson, "sex", "SNZ_gender", "gender")
						: csv(residentValue(resident, "sex", "SNZ_gender", "gender")),
					resident == null ? attribute(baselinePerson, "income", "SNZ_hhIncome", "hhIncome")
						: csv(residentValue(resident, "income")),
					group,
					policyName,
					Integer.toString(index + 1),
					csv(purpose),
					csv(baselineTrip.getDestinationActivity().getType()),
					baselineMode,
					policyMode,
					Boolean.toString(
						!baselineMode.equals(policyMode)
					),
					String.format(
						Locale.ROOT,
						"%.3f",
						distanceKm
					)
				));

				if (resident != null) {
					writer.write("," + csv(residentValue(resident, "economic_status"))
						+ "," + csv(residentValue(resident, "employment")));
				}
				writer.newLine();
			}
			audit.printRecord(policyName, baselinePerson.getId(), group,
				included == comparableTrips ? "matched" : "activity_endpoint_mismatch",
				comparableTrips, comparableTrips, included, comparableTrips - included, comparableTrips - included);
		}
	}

	// Check exact activity type and location, with a one-metre coordinate tolerance.
	private static boolean sameActivity(Activity before, Activity after) {
		if (!java.util.Objects.equals(before.getType(), after.getType())) return false;
		if (before.getCoord() != null && after.getCoord() != null) {
			return CoordUtils.calcEuclideanDistance(before.getCoord(), after.getCoord()) <= 1.0;
		}
		return before.getLinkId() != null && before.getLinkId().equals(after.getLinkId());
	}

	private static String attribute(Person person, String... names) {
		for (String name : names) {
			Object value = person.getAttributes().getAttribute(name);
			if (value != null) {
				return csv(value.toString());
			}
		}
		return "";
	}

	private static double calculateBeelineDistanceKm(
		TripStructureUtils.Trip trip
	) {
		Coord origin =
			trip.getOriginActivity().getCoord();

		Coord destination =
			trip.getDestinationActivity().getCoord();

		if (origin == null || destination == null) {
			return -1.0;
		}

		return CoordUtils.calcEuclideanDistance(
			origin,
			destination
		) / 1000.0;
	}

	private static String normalizePurpose(String activityType) {

		if (activityType == null) {
			return "unknown";
		}

		String type =
			activityType.toLowerCase(Locale.ROOT);

		if (type.startsWith("work")) {
			return "work";
		}

		if (type.startsWith("educ")
			|| type.startsWith("school")
			|| type.startsWith("university")) {
			return "education";
		}

		if (type.startsWith("shop")) {
			return "shopping";
		}

		if (type.startsWith("leisure")) {
			return "leisure";
		}

		if (type.startsWith("home")) {
			return "home";
		}

		return "other";
	}

	private static boolean hasActivityInsidePolicyArea(
		Plan plan
	) {
		return plan.getPlanElements().stream()
			.filter(Activity.class::isInstance)
			.map(Activity.class::cast)
			.map(Activity::getCoord)
			.filter(coord -> coord != null)
			.anyMatch(
				PopulationReactionDetailedAnalysis
					::isInsidePolicyArea
			);
	}

	private static boolean isInsidePolicyArea(Coord coord) {
		return coord.getX() >= MIN_X
			&& coord.getX() <= MAX_X
			&& coord.getY() >= MIN_Y
			&& coord.getY() <= MAX_Y;
	}

	private static String identifyMainMode(
		List<Leg> legs
	) {
		if (legs.stream().anyMatch(leg ->
			"pt".equals(leg.getMode())
				|| "transit_walk".equals(leg.getMode()))) {
			return "pt";
		}

		if (legs.stream().anyMatch(leg ->
			"car".equals(leg.getMode()))) {
			return "car";
		}

		if (legs.stream().anyMatch(leg ->
			"ride".equals(leg.getMode()))) {
			return "ride";
		}

		if (legs.stream().anyMatch(leg ->
			"bike".equals(leg.getMode()))) {
			return "bike";
		}

		if (legs.stream().anyMatch(leg ->
			"walk".equals(leg.getMode())
				|| "non_network_walk".equals(
				leg.getMode()
			))) {
			return "walk";
		}

		return "other";
	}

	private static String csv(String value) {
		if (value == null) {
			return "";
		}

		return "\""
			+ value.replace("\"", "\"\"")
			+ "\"";
	}
}
