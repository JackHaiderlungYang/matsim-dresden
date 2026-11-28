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
 * Compares person-subpopulation selected plans using baseline-fixed groups.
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
            + (extreme ? "100-iteration extremes" : "500-iteration policies"));
        System.out.println("MATCHING OUTPUT: " + directory.toAbsolutePath());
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
					+ "beeline_distance_km"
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
					policyScenario, audit
				);
			}
		}

        if (extreme) writeModeTransitions(detailedOutput);
        else writePolicyResults(detailedOutput);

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
                String age = demographicBand(row.get("age"), new int[]{18, 30, 45, 65},
                    "under_18", "18_29", "30_44", "45_64", "65_plus");
                String purpose = row.get("purpose");
                String local = "affected".equals(row.get("group")) ? "activity_inside" : "activity_outside";
                // Overall and local scopes are separate views, not additive categories.
                for (String scope : List.of("all_person", local)) {
                    comparisons.computeIfAbsent(List.of(policy, scope), k -> new ResultStatistics()).add(person, before, after);
                    for (var key : List.of(List.of(policy, scope, "age", age),
                        List.of(policy, scope, "purpose", purpose))) {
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
            "500 iterations; baseline-500 versus four policy variants; subpopulation=person only.\n"
            + "Main presentation scope: all_person. activity_inside/outside are separate baseline-fixed activity cohorts.\n"
            + "Do not add all_person to the local scopes. These cohorts are not a complete policy-exposure definition.\n"
            + "All summaries use matched trips, not baseline-car trips only. Unmatched trips are in matching-check.\n"
            + "Persons are unique within a row; one person can occur in several purposes and mode pairs. Do not sum such person counts.\n"
            + "Sample counts refer to 1%; scaled_100pct counts multiply by 100. Rates use the explicitly named denominator.\n"
            + "Shares include all five modes. Car change is entries minus exits; it does not mean all other trips are unchanged.\n"
            + "An empty rate means denominator zero. Cross tables count observed matching outcomes, not individual motives.\n"
            + "policy-comparison: overall comparison; who-reacts: age/purpose; mode-transitions: Sankey-ready mode pairs;\n"
            + "age-purpose-transitions: joint age/purpose/mode pairs; detailed/matching-check: audit; car-balance: arithmetic check.\n"
            + "Spatial bridge and residential results were retained separately; traffic volumes are not unique-person counts.\n");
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
		Scenario policyScenario, CSVPrinter audit
	) throws IOException {

		for (Person baselinePerson :
			baselineScenario.getPopulation()
				.getPersons().values()) {

			if (!"person".equals(baselinePerson.getAttributes().getAttribute("subpopulation"))) {
                continue;
            }

			Person policyPerson =
				policyScenario.getPopulation()
					.getPersons()
					.get(baselinePerson.getId());

            Plan selected = baselinePerson.getSelectedPlan();
            String auditGroup = selected != null && hasActivityInsidePolicyArea(selected) ? "affected" : "outside";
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
				hasActivityInsidePolicyArea(baselinePlan)
					? "affected"
					: "outside";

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
					attribute(baselinePerson, "SNZ_age", "age"),
					attribute(baselinePerson, "sex", "SNZ_gender", "gender"),
					attribute(baselinePerson, "income", "SNZ_hhIncome", "hhIncome"),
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
