package org.matsim.analysis;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVPrinter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import org.matsim.api.core.v01.Coord;
import org.matsim.api.core.v01.network.Network;
import org.matsim.core.network.NetworkUtils;
import org.matsim.core.utils.geometry.transformations.TransformationFactory;

/**
 * Reads daily car volume from one A4 bridge link per direction and reports changes against
 * the baseline. The volume table uses the traffic CSV values at their original scale.
 * The second CSV uses event-based trip counts in the simulation sample.
 * A third CSV compares residential-road car volumes inside and near the policy area.
 */
public final class A4BridgeVolumeAnalysis {

	private static final String NORTHEAST_LINK = "31059226";
	private static final String SOUTHWEST_LINK = "318199257";
	private static final List<String> RUNS = List.of(
		"baseline-500",
		"speed30-zone-500",
		"roadpricing-500",
		"pt-frequency-500"
	);

	public static void main(String[] args) throws IOException, javax.xml.stream.XMLStreamException {
		Path input = args.length > 0 ? Path.of(args[0]) : Path.of("output");
		Path result = args.length > 1 ? Path.of(args[1])
			: input.resolve("analysis/500/a4-bridge-car-volume.csv");

		var volumes = new LinkedHashMap<String, BridgeVolume>();
		var allVolumes = new LinkedHashMap<String, Map<String, Double>>();
		for (String run : RUNS) {
			Path file = input.resolve(run).resolve("analysis/traffic/traffic_stats_by_link_daily.csv");
			Map<String, Double> traffic = readVolume(file);
			allVolumes.put(run, traffic);
			if (!traffic.containsKey(NORTHEAST_LINK) || !traffic.containsKey(SOUTHWEST_LINK)) {
				throw new IOException("Missing A4 bridge link in " + file);
			}
			volumes.put(run, new BridgeVolume(traffic.get(NORTHEAST_LINK), traffic.get(SOUTHWEST_LINK)));
		}
		BridgeVolume baseline = volumes.get(RUNS.getFirst());

		Files.createDirectories(result.toAbsolutePath().getParent());
		Path detours = result.resolveSibling("a4-bridge-route-detours.csv");
		if (result.toAbsolutePath().normalize().equals(detours.toAbsolutePath().normalize())) {
			throw new IllegalArgumentException("Volume and route comparison outputs must use distinct paths");
		}
		Path residential = result.resolveSibling("residential-traffic-links.csv");
		if (result.toAbsolutePath().normalize().equals(residential.toAbsolutePath().normalize())) {
			throw new IllegalArgumentException("Bridge and residential outputs must use distinct paths");
		}
		writeResidentialTraffic(input, residential, allVolumes);
		A4BridgeRouteAnalysis.write(input, detours, RUNS);
		try (var writer = Files.newBufferedWriter(result);
			 var csv = new CSVPrinter(writer, CSVFormat.DEFAULT)) {
			csv.printRecord("scenario", "northeast_car_per_day", "southwest_car_per_day",
				"total_car_per_day", "northeast_change", "southwest_change",
				"total_change", "total_change_pct");
			for (var entry : volumes.entrySet()) {
				BridgeVolume volume = entry.getValue();
				double change = volume.total() - baseline.total();
				csv.printRecord(entry.getKey(), volume.northeast(), volume.southwest(),
					volume.total(), volume.northeast() - baseline.northeast(),
					volume.southwest() - baseline.southwest(), change,
					baseline.total() == 0 ? "" : String.format(Locale.ROOT, "%.2f", 100 * change / baseline.total()));
			}
		}
		System.out.println("A4 bridge comparison written to " + result.toAbsolutePath());
	}

    // Read each traffic file once and reuse it for the bridge and local-road comparisons.
    private static Map<String, Double> readVolume(Path file) throws IOException {
        Map<String, Double> volumes = new HashMap<>();
        var format = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).build();
        try (var reader = Files.newBufferedReader(file); var records = format.parse(reader)) {
            for (var row : records) {
                String id = row.get("link_id");
                double volume = Double.parseDouble(row.get("vol_car"));
                if (!Double.isFinite(volume) || volume < 0 || volumes.putIfAbsent(id, volume) != null) {
                    throw new IOException("Invalid or duplicate car volume: " + id + " in " + file);
                }
            }
        }
        return volumes;
    }

    private static void writeResidentialTraffic(Path input, Path result,
            Map<String, Map<String, Double>> volumes) throws IOException {

        Network network = NetworkUtils.readNetwork(input.resolve(
            "baseline-500/dresden-v1.1-1pct.output_network.xml.zst").toString());
        var transform = TransformationFactory.getCoordinateTransformation("WGS84", "EPSG:25832");
        Coord sw = transform.transform(new Coord(13.724, 51.049));
        Coord ne = transform.transform(new Coord(13.748, 51.064));
        double minX = Math.min(sw.getX(), ne.getX()), maxX = Math.max(sw.getX(), ne.getX());
        double minY = Math.min(sw.getY(), ne.getY()), maxY = Math.max(sw.getY(), ne.getY());
        Map<String, Double> baseline = volumes.get("baseline-500");

        // Road type is a residential-road proxy. Flow increases do not prove matched detours.
        // Keep the input CSV scale and all-car coverage; this is not a person-only analysis.
        try (var writer = Files.newBufferedWriter(result);
             var csv = new CSVPrinter(writer, CSVFormat.DEFAULT)) {
            csv.printRecord("scenario", "link_id", "street", "road_type", "zone",
                "baseline_car_per_day", "policy_car_per_day", "change_car_per_day");

            for (var link : network.getLinks().values()) {
                if (!link.getAllowedModes().contains("car")) continue;
                Object attribute = link.getAttributes().getAttribute("type");
                String type = attribute == null ? "" : attribute.toString().replace("highway.", "");
                if (!"residential".equals(type) && !"living_street".equals(type)) continue;

                double x = (link.getFromNode().getCoord().getX() + link.getToNode().getCoord().getX()) / 2;
                double y = (link.getFromNode().getCoord().getY() + link.getToNode().getCoord().getY()) / 2;
                double dx = Math.max(Math.max(minX - x, 0), x - maxX);
                double dy = Math.max(Math.max(minY - y, 0), y - maxY);
                double distance = Math.hypot(dx, dy);
                if (distance > 1000) continue;

                String id = link.getId().toString();
                String zone = distance == 0 ? "inside_policy_area" : "outside_within_1000m";
                Object name = link.getAttributes().getAttribute("name");
                for (String run : RUNS) {
                    if (run.equals("baseline-500")) continue;
                    Double before = baseline.get(id), after = volumes.get(run).get(id);
                    if (before == null || after == null) {
                        throw new IOException("Missing traffic volume: " + run + ", link " + id);
                    }
                    csv.printRecord(run, id, name == null ? "" : name, type, zone,
                        before, after, after - before);
                }
            }
        }
        System.out.println("Residential-road comparison written to " + result.toAbsolutePath());
    }

	private record BridgeVolume(double northeast, double southwest) {
		double total() {
			return northeast + southwest;
		}
	}
}

