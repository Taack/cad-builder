package org.taack.cad.dsl

import groovy.transform.CompileStatic
import org.taack.cad.dsl.kernel.CadKernels
import org.taack.cad.dsl.kernel.InsulationPaths

import java.util.concurrent.ConcurrentHashMap
import java.util.function.Function
import java.util.stream.Collectors

/**
 * The clearances and creepage distances between the conductors of an assembly, as IEC 60664-1 measures them:
 * <ul>
 * <li>a clearance is the shortest path through the air, around the insulating parts and the other conductors;</li>
 * <li>a creepage distance is the shortest path along the surfaces of the insulating parts, crossing through the air
 * the gaps narrower than the groove width X of the pollution degree (0.25 mm for 1, 1.0 mm for 2, 1.5 mm for 3), at
 * the bottom of the wider grooves as across the narrow ones, and the joints between the parts.</li>
 * </ul>
 * Both are measured on meshes of the solids, made once: the paths bend at points spaced along the edges of the meshes,
 * then slide along them to the shortest path. A floating conductor, joined to no circuit, between two others adds the
 * gaps on both sides: the gaps between the circuits are the shortest ones, straight or by floating conductors.
 * <pre>
 * def insulation = new Insulation([earth: [stirrup], pole: [busbar, electrode]], [screw: [screw]], [housing, base])
 * Gap clearance = insulation.clearance('earth', 'pole')
 * Gap creepage = insulation.creepage('earth', 'pole', 1.0d)
 * </pre>
 */
@CompileStatic
final class Insulation {
    /** The largest deviation of the meshes from the faces, in mm */
    static final double DEFLECTION = 0.02d
    /** The largest spacing of the points along the edges of the meshes, in mm */
    static final double STEP = 0.5d
    /**
     * Conductive parts closer than this touch, in mm: the joints of the models converted from STEP files, soldered,
     * crimped or pressed, leave a few hundredths between the parts
     */
    static final double CONTACT = 0.1d

    private static final String AIR = 'clearance'
    private static final String SURFACE = 'creepage'

    // the circuits, then the floating conductors
    private final List<String> names
    private final int circuitCount
    private final InsulationPaths paths
    // the gaps searched between two conductors, by no floating one, by kind and pair: found, or as long as the limit
    // they were searched up to
    private final Map<String, Gap> searched = new ConcurrentHashMap<>()

    /** A search between two conductors, by their indices, up to a limit */
    private static interface Search {
        Gap find(int from, int to, double limit)
    }

    /**
     * @param conductors The conductive solids, by conductor: the solids of a conductor touch or are joined
     * @param insulators The insulating solids
     * @param deflection The largest deviation of the meshes from the faces, in mm: smaller is more precise and slower
     * @param step The largest spacing of the points along the edges of the meshes, in mm: smaller finds more paths
     * and is slower
     */
    Insulation(Map<String, List<? extends CadDslSolid>> conductors, List<? extends CadDslSolid> insulators,
               double deflection = DEFLECTION, double step = STEP) {
        this(conductors, [:], insulators, deflection, step)
    }

    /**
     * @param circuits The conductive solids, by circuit: the solids of a circuit touch or are joined
     * @param floating The conductive solids joined to no circuit, by conductor: the gaps between the circuits may go
     * by them
     * @param insulators The insulating solids
     * @param deflection The largest deviation of the meshes from the faces, in mm, as above
     * @param step The largest spacing of the points along the edges of the meshes, in mm, as above
     */
    Insulation(Map<String, List<? extends CadDslSolid>> circuits, Map<String, List<? extends CadDslSolid>> floating,
               List<? extends CadDslSolid> insulators, double deflection = DEFLECTION, double step = STEP) {
        Collection<String> both = circuits.keySet().intersect(floating.keySet())
        if (both) throw new IllegalArgumentException("conductors both circuits and floating: $both")
        names = (circuits.keySet() + floating.keySet()) as List<String>
        circuitCount = circuits.size()
        List<ICadDslVisitor> solids = []
        List<Integer> groups = []
        (circuits + floating).eachWithIndex { String name, List<? extends CadDslSolid> parts, int i ->
            parts.each { CadDslSolid s -> solids << s.visitor; groups << i }
        }
        insulators.each { CadDslSolid s -> solids << s.visitor; groups << -1 }
        paths = CadKernels.get().insulationPaths(solids, groups as int[], deflection, step)
    }

    /**
     * The insulation of conductive parts, those touching each other making one conductor, and of insulating ones
     * @param parts The conductive parts, by name
     * @param circuits The circuits, by the name of one of their parts: a conductor is in the first circuit given for
     * one of its parts, and the conductors of a circuit are joined. A conductor with none of its parts given is
     * floating, named after its first part.
     * @param insulators The insulating parts
     * @param contact Conductive parts closer than this touch, in mm
     */
    static Insulation fromParts(Map<String, ? extends CadDslSolid> parts, Map<String, String> circuits,
                                List<? extends CadDslSolid> insulators, double contact = CONTACT,
                                double deflection = DEFLECTION, double step = STEP) {
        Set<String> unknown = circuits.keySet() - parts.keySet()
        if (unknown) throw new IllegalArgumentException("no conductive parts named $unknown")
        List<String> names = parts.keySet() as List<String>
        List<CadDslSolid> solids = parts.values() as List<CadDslSolid>
        int[] conductor = touching(solids, contact)
        Map<Integer, String> circuitOf = [:]
        circuits.each { String part, String circuit -> circuitOf.putIfAbsent(root(conductor, names.indexOf(part)), circuit) }
        Map<String, List<CadDslSolid>> joined = [:], floating = [:]
        names.eachWithIndex { String name, int i ->
            int r = root(conductor, i)
            String circuit = circuitOf[r]
            if (circuit) joined.computeIfAbsent(circuit) { [] } << solids[i]
            else floating.computeIfAbsent(names[r]) { [] } << solids[i]
        }
        new Insulation(joined as Map<String, List<? extends CadDslSolid>>, floating as Map<String, List<? extends CadDslSolid>>,
                insulators, deflection, step)
    }

    /**
     * @return The circuits, in the order given
     */
    List<String> getCircuits() {
        names.subList(0, circuitCount)
    }

    /**
     * @return The floating conductors, in the order given
     */
    List<String> getFloating() {
        names.subList(circuitCount, names.size())
    }

    /**
     * @param limit The length beyond which the path is not searched, in mm: the gap is then at least limit long, and
     * has no path. The longer the paths, the longer their search, in an assembly whose parts close the space around
     * the conductors.
     * @return The clearance between two conductors, the shortest path through the air, straight or by floating
     * conductors
     */
    Gap clearance(String from, String to, double limit = Double.POSITIVE_INFINITY) {
        shortest(from, to, limit, AIR) { int a, int b, double l -> paths.clearance(a, b, l) }
    }

    /**
     * @param groove The width X of the grooves bridged, of the pollution degree, in mm
     * @param limit The length beyond which the path is not searched, as for {@link #clearance}
     * @return The creepage distance between two conductors, the shortest path along the insulating surfaces, straight
     * or by floating conductors
     */
    Gap creepage(String from, String to, double groove, double limit = Double.POSITIVE_INFINITY) {
        shortest(from, to, limit, "$SURFACE $groove".toString()) { int a, int b, double l -> paths.creepage(a, b, groove, l) }
    }

    /**
     * @return The clearances between every two circuits, the first one given first, searched in parallel, as
     * {@link #clearance}
     */
    List<Gap> clearances(double limit = Double.POSITIVE_INFINITY) {
        pairs().parallelStream().map({ List<String> p -> clearance(p[0], p[1], limit) } as Function<List<String>, Gap>)
                .collect(Collectors.toList())
    }

    /**
     * @return The creepage distances between every two circuits, the first one given first, searched in parallel,
     * as {@link #creepage}
     */
    List<Gap> creepages(double groove, double limit = Double.POSITIVE_INFINITY) {
        pairs().parallelStream().map({ List<String> p -> creepage(p[0], p[1], groove, limit) } as Function<List<String>, Gap>)
                .collect(Collectors.toList())
    }

    // Best first from the source, through the floating conductors: each leg searched up to the length the path
    // still has to beat, the limit or the shortest path to the target found so far. From each conductor, the leg to
    // the target is searched first, to bound those to the floating conductors, searched in parallel.
    private Gap shortest(String from, String to, double limit, String kind, Search search) {
        int source = index(from), target = index(to)
        List<Integer> floating = ((circuitCount..<names.size()) as List<Integer>) - [source, target]
        Map<Integer, Double> reached = [(source): 0.0d]
        Map<Integer, List<Gap>> legs = [(source): [] as List<Gap>]
        Set<Integer> settled = []
        double bound = limit
        boolean joined = false
        while (true) {
            Integer u = reached.findAll { Integer v, Double d -> !(v in settled) && d < bound }.min { it.value }?.key
            if (u == null || u == target) break
            settled << u
            double at = reached[u]
            Map<Integer, Gap> found = [(target): direct(u, target, bound - at, kind, search)]
            if (found[target].found) bound = Math.min(bound, at + found[target].length)
            double budget = bound - at
            List<Integer> open = floating.findAll { int v -> !(v in settled) }
            found.putAll(open.parallelStream().collect(Collectors.toMap({ int v -> v } as Function<Integer, Integer>,
                    { int v -> direct(u, v, budget, kind, search) } as Function<Integer, Gap>)))
            found.each { Integer v, Gap leg ->
                if (!Double.isInfinite(leg.length)) joined = true
                double d = at + leg.length
                if (!leg.found || d > bound || reached.containsKey(v) && d >= reached[v]) return
                reached[v] = d
                legs[v] = legs[u] + [leg]
            }
        }
        if (legs[target]) return Gap.by(legs[target])
        new Gap(from, to, joined ? limit : Double.POSITIVE_INFINITY, [])
    }

    // The gap between two conductors, by no floating one, searched once up to the longest limit asked
    private Gap direct(int from, int to, double limit, String kind, Search search) {
        int a = Math.min(from, to), b = Math.max(from, to)
        String key = "$kind $a $b".toString()
        Gap gap = searched[key]
        if (gap == null || !gap.found && gap.length < limit) {
            Gap kernel = search.find(a, b, limit)
            gap = new Gap(names[a], names[b], kernel.length, kernel.path)
            searched[key] = gap
        }
        from == a ? gap : gap.reversed()
    }

    private List<List<String>> pairs() {
        List<List<String>> pairs = []
        for (int i = 0; i < circuitCount; i++) for (int j = i + 1; j < circuitCount; j++) pairs << [names[i], names[j]]
        pairs
    }

    private int index(String conductor) {
        int i = names.indexOf(conductor)
        if (i < 0) throw new IllegalArgumentException("no conductor '$conductor' in $names")
        i
    }

    // For each solid, the index of one it touches, of itself for the first of its conductor
    private static int[] touching(List<CadDslSolid> solids, double contact) {
        int n = solids.size()
        int[] conductor = (0..<n) as int[]
        List<Measures> boxes = solids.collect { CadDslSolid s -> s.measure() }
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                int ri = root(conductor, i), rj = root(conductor, j)
                if (ri == rj || boxGap(boxes[i], boxes[j]) >= contact) continue
                if (solids[i].distance(solids[j]) < contact) conductor[Math.max(ri, rj)] = Math.min(ri, rj)
            }
        }
        conductor
    }

    private static int root(int[] conductor, int i) {
        int r = i
        while (conductor[r] != r) r = conductor[r]
        r
    }

    // At most the distance between the solids, to skip measuring it when they are far apart
    private static double boxGap(Measures a, Measures b) {
        double x = Math.max(0.0d, Math.max(a.min.x - b.max.x, b.min.x - a.max.x))
        double y = Math.max(0.0d, Math.max(a.min.y - b.max.y, b.min.y - a.max.y))
        double z = Math.max(0.0d, Math.max(a.min.z - b.max.z, b.min.z - a.max.z))
        Math.sqrt(x * x + y * y + z * z)
    }
}
