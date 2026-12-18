package org.taack.cad.step.brep

import groovy.transform.CompileStatic
import org.taack.cad.dsl.geom.Frame
import org.taack.cad.dsl.geom.Vec
import org.taack.cad.step.part21.Entity
import org.taack.cad.step.part21.StepData

import static org.taack.cad.step.part21.StepData.bool
import static org.taack.cad.step.part21.StepData.number

/**
 * Reads the solids of a STEP file, their lengths in millimeters
 */
@CompileStatic
final class BrepReader {
    static final List<String> SOLIDS = ['MANIFOLD_SOLID_BREP', 'BREP_WITH_VOIDS']

    private final StepData data
    // millimeters per length unit of the file
    private final double scale
    private final Map<Long, Vertex> vertices = [:]
    private final Map<Long, Edge> edges = [:]
    private final Map<Long, Solid> solids = [:]

    BrepReader(StepData data) {
        this.data = data
        this.scale = lengthScale(data)
    }

    /**
     * @return Millimeters per length unit: the unit of the first context of the file, millimeters when it has none
     */
    private static double lengthScale(StepData data) {
        Entity unit = data.all('LENGTH_UNIT').find()
        if (unit == null) return 1d
        if (unit.is('SI_UNIT')) {
            switch (StepData.enumName(unit.params('SI_UNIT')[0])) {
                case 'MILLI': return 1d
                case 'CENTI': return 10d
                case 'DECI': return 100d
                case 'MICRO': return 1e-3
                case 'KILO': return 1e6
                default: return 1000d
            }
        }
        if (unit.is('CONVERSION_BASED_UNIT')) {
            String name = StepData.text(unit.params('CONVERSION_BASED_UNIT')[0])?.toUpperCase()
            if (name in ['INCH', 'IN']) return 25.4d
            if (name in ['FOOT', 'FT']) return 304.8d
        }
        1d
    }

    Solid solid(Entity e) {
        solids.computeIfAbsent(e.id) {
            List<Entity> shells = e.is('BREP_WITH_VOIDS') ?
                    [data.ref(e[1])] + data.refs(e[2]).collect { Entity v -> data.ref(v[2]) } : [data.ref(e[1])]
            new Solid(e.id, shells.collectMany { Entity shell -> data.refs(shell[1]).collect { Entity f -> face(f) } })
        }
    }

    private Face face(Entity e) {
        List<Loop> loops = data.refs(e[1]).collect { Entity bound -> loop(bound) }
        new Face(e.id, surface(data.ref(e[2])), bool(e[3]), loops)
    }

    private Loop loop(Entity bound) {
        Entity l = data.ref(bound[1])
        boolean orientation = bool(bound[2])
        boolean outer = bound.is('FACE_OUTER_BOUND')
        if (l.is('VERTEX_LOOP')) return new Loop([], vertex(data.ref(l[1])), outer)
        List<Coedge> coedges = data.refs(l[1]).collect { Entity oe ->
            Edge edge = edge(data.ref(oe[3]))
            Coedge c = new Coedge(edge, bool(oe[4]) == orientation)
            edge.coedges << c
            c
        }
        new Loop(orientation ? coedges : coedges.reverse(), null, outer)
    }

    private Vertex vertex(Entity e) {
        vertices.computeIfAbsent(e.id) { new Vertex(e.id, point(data.ref(e[1]))) }
    }

    private Edge edge(Entity e) {
        edges.computeIfAbsent(e.id) {
            new Edge(e.id, vertex(data.ref(e[1])), vertex(data.ref(e[2])), curve(data.ref(e[3])), bool(e[4]))
        }
    }

    private Curve curve(Entity e) {
        if (e.isAny(['SURFACE_CURVE', 'SEAM_CURVE', 'INTERSECTION_CURVE'])) {
            return curve(data.ref((e.params('SURFACE_CURVE') ?: e.params('SEAM_CURVE') ?: e.params('INTERSECTION_CURVE'))[1]))
        }
        if (e.is('LINE')) {
            Entity v = data.ref(e[2])
            return new LineCurve(point(data.ref(e[1])), direction(data.ref(v[1])))
        }
        if (e.is('CIRCLE')) return new ConicCurve(placement(data.ref(e[1])), length(e[2]), length(e[2]))
        if (e.is('ELLIPSE')) return new ConicCurve(placement(data.ref(e[1])), length(e[2]), length(e[3]))
        if (e.isAny(['B_SPLINE_CURVE', 'B_SPLINE_CURVE_WITH_KNOTS'])) return spline(e)
        if (e.is('TRIMMED_CURVE')) return curve(data.ref(e[1]))
        new OtherCurve(e.type)
    }

    // A B-spline curve, simple or rational (a complex entity, its records apart)
    private Curve spline(Entity e) {
        List<Object> curve = e.params('B_SPLINE_CURVE') ?: e.params('B_SPLINE_CURVE_WITH_KNOTS')
        List<Object> knotted = e.params('B_SPLINE_CURVE_WITH_KNOTS')
        boolean complex = e.complex
        int degree = (int) number(complex ? curve[0] : curve[1])
        List<Vec> poles = data.refs(complex ? curve[1] : curve[2]).collect { Entity p -> point(p) }
        List<Object> mults = (List<Object>) (complex ? knotted[0] : knotted[6])
        List<Object> values = (List<Object>) (complex ? knotted[1] : knotted[7])
        List<Double> knots = []
        mults.eachWithIndex { Object m, int i -> ((int) number(m)).times { knots << number(values[i]) } }
        List<Object> rational = e.params('RATIONAL_B_SPLINE_CURVE')
        double[] weights = rational ? ((List<Object>) rational[0]).collect { Object w -> number(w) } as double[] : null
        new SplineCurve(degree, poles, weights, knots as double[])
    }

    private Surface surface(Entity e) {
        if (e.isAny(['B_SPLINE_SURFACE', 'B_SPLINE_SURFACE_WITH_KNOTS'])) return splineSurface(e)
        switch (e.type) {
            case 'PLANE': return new PlaneSurface(placement(data.ref(e[1])))
            case 'CYLINDRICAL_SURFACE': return new ConeSurface(placement(data.ref(e[1])), length(e[2]), 0)
            case 'CONICAL_SURFACE': return new ConeSurface(placement(data.ref(e[1])), length(e[2]), angle(e[3]))
            case 'SPHERICAL_SURFACE': return new SphereSurface(placement(data.ref(e[1])), length(e[2]))
            case 'TOROIDAL_SURFACE': return new TorusSurface(placement(data.ref(e[1])), length(e[2]), length(e[3]))
            case 'SURFACE_OF_REVOLUTION':
                Entity axis = data.ref(e[2])
                return new RevolvedSurface(new Frame(point(data.ref(axis[1])), direction(data.ref(axis[2]))), curve(data.ref(e[1])))
            case 'SURFACE_OF_LINEAR_EXTRUSION':
                return new ExtrusionSurface(curve(data.ref(e[1])), direction(data.ref(data.ref(e[2])[1])))
            default: return new OtherSurface(e.type)
        }
    }

    // A B-spline surface, simple or rational (a complex entity, its records apart)
    private Surface splineSurface(Entity e) {
        List<Object> surface = e.params('B_SPLINE_SURFACE') ?: e.params('B_SPLINE_SURFACE_WITH_KNOTS')
        List<Object> knotted = e.params('B_SPLINE_SURFACE_WITH_KNOTS')
        if (knotted == null) return new OtherSurface(e.type)
        boolean complex = e.complex
        int offset = complex ? 0 : 1
        int uDegree = (int) number(surface[offset])
        int vDegree = (int) number(surface[offset + 1])
        List<List<Vec>> poles = ((List<Object>) surface[offset + 2]).collect { Object row -> data.refs(row).collect { Entity p -> point(p) } }
        int k = complex ? 0 : 8
        double[] uKnots = expanded((List<Object>) knotted[k], (List<Object>) knotted[k + 2])
        double[] vKnots = expanded((List<Object>) knotted[k + 1], (List<Object>) knotted[k + 3])
        List<Object> rational = e.params('RATIONAL_B_SPLINE_SURFACE')
        List<List<Double>> weights = rational ? ((List<Object>) rational[0]).collect { Object row -> ((List<Object>) row).collect { Object w -> number(w) } } : null
        new SplineSurface(uDegree, vDegree, poles, weights, uKnots, vKnots)
    }

    private static double[] expanded(List<Object> mults, List<Object> values) {
        List<Double> knots = []
        mults.eachWithIndex { Object m, int i -> ((int) number(m)).times { knots << number(values[i]) } }
        knots as double[]
    }

    // A plane angle: STEP files write them in radians, or in degrees then above pi / 2 for a cone
    private static double angle(Object p) {
        double a = number(p)
        Math.abs(a) > Math.PI / 2 + 1e-9 ? Math.toRadians(a) : a
    }

    Frame placement(Entity e) {
        Vec origin = point(data.ref(e[1]))
        Entity z = data.ref(e[2]), x = e.params.size() > 3 ? data.ref(e[3]) : null
        new Frame(origin, z ? direction(z) : Vec.vZ, x ? direction(x) : null)
    }

    Vec point(Entity e) {
        List<Object> c = (List<Object>) e[1]
        new Vec(length(c[0]), length(c[1]), c.size() > 2 ? length(c[2]) : 0d)
    }

    static Vec direction(Entity e) {
        List<Object> c = (List<Object>) e[1]
        Geometry.unit(new Vec(number(c[0]), number(c[1]), c.size() > 2 ? number(c[2]) : 0d))
    }

    private double length(Object p) {
        number(p) * scale
    }
}
