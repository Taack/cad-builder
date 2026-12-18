"""
FreeCAD kernel of the CAD DSL: what org.taack.cad.occt.CadDslVisitor does with OCCT shapes, done with the features
of a FreeCAD document, so that the model can be saved as an editable FCStd file.

Primitives are Part::Box, Part::Cylinder, ...; contours drawn on a face are sketches, and the face they bound a
Part::Face; prisms are Part::Extrusion, booleans Part::Cut, Part::MultiFuse, Part::MultiCommon; moved and patterned
copies are Part::Compound. The numbers given to the features are kept, so that those equal to a parameter (see
CadDsl.param) are bound to its cell of the Params spreadsheet when the document is saved.
"""
import importlib.util
import math
import os
import re
import subprocess
import sys

import FreeCAD as App
import Part
import Sketcher

V = App.Vector
V2 = App.Base.Vector2d
G = Part.Geom2d

FACE_MAKER = 'Part::FaceMakerBullseye'
# A link is named as the part it shows. The preferences are not saved (see cad_dsl_server.py)
App.ParamGet('User parameter:BaseApp/Preferences/Document').SetBool('DuplicateLabels', True)
# Distance under which two end points of a sketch are joined by a coincident constraint
COINCIDENCE = 1e-5
# Contours of more edges are not constrained: solving the sketch would take long
MAX_CONSTRAINED = 200
# Sketches of more geometries are not dimensioned: they are solved again for each contour added
MAX_DIMENSIONED = 400
# Sine of the angle under which a line is horizontal or vertical
ALIGNMENT = 1e-7
# The constraints holding a number, which a parameter can drive
DIMENSIONS = ('Radius', 'Diameter', 'Distance', 'DistanceX', 'DistanceY', 'Angle')
PLATE_C0 = 0

# Models, assemblies and parts known to the JVM, by handle
handles = {}
# 2D constructions shared with the JVM (circles, arcs, ...), by id
constructions = {}
# Parameters of the model, name -> value (see CadDsl.param)
params = {}
_last_handle = [0]


def register(o):
    _last_handle[0] += 1
    handles[_last_handle[0]] = o
    return _last_handle[0]


def dispatch(handle, method, args):
    if handle is not None:
        return getattr(handles[handle], method)(*args)
    if '.' in method:
        module, name = method.rsplit('.', 1)
        return getattr(sys.modules[module], name)(*args)
    return FUNCTIONS[method](*args)


# ---------------------------------------------------------------------------------------------------------------------
# Vectors and frames
# ---------------------------------------------------------------------------------------------------------------------

def vec(a):
    return None if a is None else V(a[0], a[1], a[2])


def pt(a):
    return None if a is None else (float(a[0]), float(a[1]))


def v2(p):
    return V2(p[0], p[1])


def xyz(v):
    return [v.x, v.y, v.z]


def unit(v):
    n = v.Length
    if n == 0:
        raise ValueError('Null direction')
    return V(v.x / n, v.y / n, v.z / n)


def placement(origin, x, y):
    """Placement of the frame of origin and x, y directions (y made perpendicular to x)."""
    x = unit(x)
    z = unit(x.cross(y))
    y = z.cross(x)
    return App.Placement(origin, App.Rotation(x, y, z, 'ZXY'))


def plane_frame(origin, x, y):
    """Plane whose (u, v) parameters run along x and y from origin."""
    plane = Part.Plane()
    plane.transform(placement(origin, x, y).toMatrix())
    return plane


def frame_of(surface):
    """Placement of the (u, v) frame of a planar surface."""
    o = surface.value(0, 0)
    return placement(o, surface.value(1, 0) - o, surface.value(0, 1) - o)


def ax3(origin, normal, x):
    """As gp_Ax3(origin, normal, x): z normal, x projected on the plane normal to it."""
    z = unit(normal)
    x = unit(x - z * x.dot(z))
    return placement(origin, x, z.cross(x))


def to_placement(m):
    """Placement of the 12 values a11, a12, ... a34 of a Trsf."""
    return App.Placement(App.Matrix(m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7], m[8], m[9], m[10], m[11],
                                    0, 0, 0, 1))


def coplanar(pl, other):
    n1 = pl.Rotation.multVec(V(0, 0, 1))
    n2 = other.Rotation.multVec(V(0, 0, 1))
    return abs(abs(n1.dot(n2)) - 1) < 1e-9 and abs((other.Base - pl.Base).dot(n1)) < 1e-7


def corner_of_moved(c1, c2, normal, corner):
    """Where two moved curves, ('line', point, direction) or ('circle', center, radius), meet, in the plane of normal:
    the intersection nearest to the corner they moved from"""
    # a few square microns of slack, as the curves of a corner nearly tangent may just miss each other
    slack = 1e-6
    if c1[0] == 'circle' and c2[0] == 'line':
        c1, c2 = c2, c1
    if c1[0] == 'line' and c2[0] == 'line':
        (_, q1, u1), (_, q2, u2) = c1, c2
        k = ((q2 - q1).cross(u2)).dot(normal) / (u1.cross(u2)).dot(normal)
        return q1 + u1 * k
    if c1[0] == 'line':
        (_, q, u), (_, c, r) = c1, c2
        u = unit(u)
        w = q - c
        b = u.dot(w)
        disc = b * b - (w.dot(w) - r * r)
        if disc < -slack:
            raise ValueError('A prism with a draft of a contour whose line and arc moved do not meet at their corner')
        h = math.sqrt(max(disc, 0.0))
        points = [q + u * (-b - h), q + u * (-b + h)]
    else:
        (_, ca, ra), (_, cb, rb) = c1, c2
        between = cb - ca
        dist = between.Length
        if dist < 1e-9:
            raise ValueError('A prism with a draft of a contour with a corner between concentric arcs')
        along = (ra * ra - rb * rb + dist * dist) / (2 * dist)
        h2 = ra * ra - along * along
        if h2 < -slack:
            raise ValueError('A prism with a draft of a contour whose arcs moved do not meet at their corner')
        h = math.sqrt(max(h2, 0.0))
        base = ca + unit(between) * along
        across = unit(normal.cross(between))
        points = [base + across * h, base - across * h]
    return min(points, key=lambda p: (p - corner).Length)


def offset_wire(wire, normal, d):
    """The wire of lines and arcs, in a plane of normal, moved by d to the left of its edges, edge by edge: lines
    shifted, arcs of radius changed, their ends moved along their common normal (or to the intersection of the moved
    curves at a corner)"""
    edges = []
    for e in wire.OrderedEdges:
        a, b = e.firstVertex().Point, e.lastVertex().Point
        p0, p1 = e.FirstParameter, e.LastParameter
        if e.Orientation == 'Reversed':
            a, b, p0, p1 = b, a, p1, p0
        mid = e.valueAt((e.FirstParameter + e.LastParameter) / 2)
        ta, tb = e.tangentAt(p0), e.tangentAt(p1)
        if e.Orientation == 'Reversed':
            ta, tb = -ta, -tb
        edges.append((e, a, b, mid, ta, tb))
    def left(t):
        return unit(normal.cross(t))
    # the ends of each edge once moved
    ends = []
    n = len(edges)
    for i in range(n):
        e, a, b, mid, ta, tb = edges[i]
        ends.append([a + left(ta) * d, b + left(tb) * d])

    def moved(i, end, t):
        e = edges[i][0]
        if isinstance(e.Curve, Part.Line):
            return 'line', end, t
        if isinstance(e.Curve, Part.Circle):
            return 'circle', e.Curve.Center, (end - e.Curve.Center).Length
        raise ValueError('A prism with a draft of a contour with a corner at a curve other than a line or an arc')

    for i in range(n):
        j = (i + 1) % n
        _, _, b1, _, _, tb1 = edges[i]
        _, a2, _, _, ta2, _ = edges[j]
        if tb1.getAngle(ta2) > 1e-6:
            # a corner: the moved curves meet away from their moved ends, the arcs lengthened or shortened
            x = corner_of_moved(moved(i, ends[i][1], tb1), moved(j, ends[j][0], ta2), normal, b1)
            ends[i][1] = x
            ends[j][0] = x
    out = []
    for (e, a, b, mid, ta, tb), (a2, b2) in zip(edges, ends):
        if isinstance(e.Curve, Part.Circle):
            c = e.Curve.Center
            r = (a2 - c).Length
            if e.isClosed():
                out.append(Part.Circle(c, e.Curve.Axis, r).toShape())
            else:
                out.append(Part.Arc(a2, c + unit(mid - c) * r, b2).toShape())
        else:
            out.append(Part.LineSegment(a2, b2).toShape())
    return Part.Wire(out)


def drafted_loft(face, direction, draft):
    """The prism with a draft of the face, as ruled lofts from its wires to their offsets, the holes cut"""
    normal = unit(face.normalAt(0, 0))
    height = direction.dot(normal)
    if abs(abs(height) - direction.Length) > 1e-6:
        raise ValueError('A prism with a draft goes along the normal of its face')

    def solid(wire, narrowing):
        # left of the wire is inside the face when it turns counterclockwise around the normal
        ccw = Part.Face(wire).normalAt(0, 0).dot(normal) > 0
        top = offset_wire(wire, normal, narrowing if ccw else -narrowing)
        top.translate(direction)
        return Part.makeLoft([wire, top], True, True)

    narrowing = abs(height) * math.tan(draft)
    result = solid(face.OuterWire, narrowing)
    for w in face.Wires:
        if not w.isSame(face.OuterWire):
            result = result.cut(solid(w, -narrowing))
    # a solid, not the compound of a cut: Part::Cut ignores a compound tool
    return result.Solids[0] if len(result.Solids) == 1 else Part.makeCompound(result.Solids)


def coords_projection(p, direction, p00):
    """Vec.coordsProjection, the 2D position of the center of a face"""
    sx = -1.0 if p.x - p00.x < 0 else 1.0
    d = V(abs(direction.x), abs(direction.y), abs(direction.z))
    t = p - p00
    return (d.z * t.x + d.x * t.y + sx * d.y * t.x, d.z * t.y - d.x * t.z + sx * d.y * t.z)


# ---------------------------------------------------------------------------------------------------------------------
# 2D shapes, as the DSL ones (org.taack.cad.dsl.geom)
# ---------------------------------------------------------------------------------------------------------------------

class Edge2d:
    def __init__(self, to):
        self.to = to


class Arc2d:
    def __init__(self, to, via):
        self.to = to
        self.via = via


class Spline2d:
    def __init__(self, through):
        self.through = through
        self.to = through[-1]


class Circle2d:
    def __init__(self, pos, radius, reverse):
        self.pos = pos
        self.radius = radius
        self.reverse = reverse


class Ellipse2d:
    def __init__(self, pos, direction, major, minor):
        self.pos = pos
        self.direction = direction
        self.major = major
        self.minor = minor


class Trimmable:
    """Arc of a closed curve; its curve is made once, its end points being asked while drawing."""
    _geom = None

    def geom(self):
        if self._geom is None:
            self._geom = self.make_geom()
        return self._geom

    @property
    def start(self):
        g = self.geom()
        p = g.value(g.FirstParameter)
        return (p.x, p.y)

    @property
    def to(self):
        g = self.geom()
        p = g.value(g.LastParameter)
        return (p.x, p.y)


class ArcOfCircle2d(Trimmable):
    def __init__(self, circle, angle1, angle2, pt_from, pt_to, reversed_):
        self.circle = circle
        self.angle1 = angle1
        self.angle2 = angle2
        self.pt_from = pt_from
        self.pt_to = pt_to
        self.reversed = reversed_

    def make_geom(self):
        # the circle of an arc is never reversed, as gp_Circ2d
        c = G.Circle2d(v2(self.circle.pos), self.circle.radius)
        if self.angle1 != self.angle2:
            arc = G.ArcOfCircle2d(c, self.angle1, self.angle2)
        elif self.pt_to is None:
            arc = G.ArcOfCircle2d(c, c.parameter(v2(self.pt_from)), self.angle1)
        else:
            arc = G.ArcOfCircle2d(c, c.parameter(v2(self.pt_from)), c.parameter(v2(self.pt_to)))
        if self.reversed:
            arc.reverse()
        return arc


class TrimmedCurve2d(Trimmable):
    def __init__(self, curve, u1, u2, reversed_):
        self.curve = curve
        self.u1 = u1
        self.u2 = u2
        self.reversed = reversed_

    def make_geom(self):
        c = self.curve
        u1, u2 = adjust_periodic(self.u1, self.u2)
        if isinstance(c, Circle2d):
            circle = G.Circle2d(v2(c.pos), c.radius)
            if c.reverse:
                # a reversed circle runs clockwise: its parameter u is the angle -u of the circle
                arc = G.ArcOfCircle2d(circle, -u2, -u1)
                arc.reverse()
            else:
                arc = G.ArcOfCircle2d(circle, u1, u2)
        else:
            arc = G.ArcOfEllipse2d(closed_geom(c), u1, u2)
        if self.reversed:
            arc.reverse()
        return arc


class Mirrored2d(Trimmable):
    def __init__(self, curve, pos, direction):
        self.curve = curve
        self.pos = pos
        self.direction = direction

    def make_geom(self):
        g = self.curve.geom().copy()
        g.mirror(v2(self.pos), v2(self.direction))
        g.reverse()
        return g


def adjust_periodic(u1, u2):
    """As ElCLib::AdjustPeriodic on [0, 2 PI]: u1 in [0, 2 PI[, u2 in ]u1, u1 + 2 PI]"""
    period = 2 * math.pi
    u1 -= math.floor(u1 / period) * period
    u2 -= math.floor((u2 - u1) / period) * period
    if u2 - u1 < 1e-12:
        u2 += period
    return u1, u2


def construction(d):
    """The 2D construction sent by the JVM: the first time its description and id, then {"ref": id}"""
    if d is None:
        return None
    if 'ref' in d:
        return constructions[d['ref']]
    t = d['t']
    if t == 'Circle2d':
        c = Circle2d(pt(d['pos']), d['radius'], d['reverse'])
    elif t == 'Ellipse2d':
        c = Ellipse2d(pt(d['pos']), pt(d['dir']), d['major'], d['minor'])
    elif t == 'ArcOfCircle2d':
        c = ArcOfCircle2d(construction(d['circle']), d['angle1'], d['angle2'], pt(d.get('from')), pt(d.get('to')),
                          d['reversed'])
    elif t == 'TrimmedCurve2d':
        c = TrimmedCurve2d(construction(d['curve']), d['u1'], d['u2'], d['reversed'])
    elif t == 'Mirrored2d':
        c = Mirrored2d(construction(d['curve']), pt(d['pos']), pt(d['dir']))
    elif t == 'Spline2d':
        c = Spline2d([pt(p) for p in d['through']])
    elif t == 'Edge2d':
        c = Edge2d(pt(d['to']))
    elif t == 'Arc2d':
        c = Arc2d(pt(d['to']), pt(d['via']))
    else:
        raise ValueError('Unsupported 2D shape: %s' % t)
    if 'id' in d:
        constructions[d['id']] = c
    return c


def closed_geom(s):
    """The 2D curve of a closed shape"""
    if isinstance(s, Circle2d):
        c = G.Circle2d(v2(s.pos), s.radius)
        if s.reverse:
            c.reverse()
        return c
    if isinstance(s, Ellipse2d):
        x, y = s.direction
        n = math.hypot(x, y)
        x, y = x / n, y / n
        cx, cy = s.pos
        return G.Ellipse2d(V2(cx + x * s.major, cy + y * s.major), V2(cx - y * s.minor, cy + x * s.minor), v2(s.pos))
    raise ValueError('Unsupported 2D closed shape: %s' % s)


def open_geom(s, start):
    """The 2D curve of an open shape drawn from start"""
    if isinstance(s, Edge2d):
        return G.Line2dSegment(v2(start), v2(s.to))
    if isinstance(s, Arc2d):
        return G.ArcOfCircle2d(v2(start), v2(s.via), v2(s.to))
    if isinstance(s, Spline2d):
        spline = G.BSplineCurve2d()
        spline.interpolate([v2(start)] + [v2(p) for p in s.through])
        return spline
    if isinstance(s, Trimmable):
        return s.geom()
    raise ValueError('Unsupported 2D shape: %s' % s)


# ---------------------------------------------------------------------------------------------------------------------
# Solids by their faces
# ---------------------------------------------------------------------------------------------------------------------

def frame_matrix(f, at):
    """Matrix of the frame [origin, z, x], moved by at"""
    o, z, x = vec(f[0]) + at, vec(f[1]), vec(f[2])
    z.normalize(); x.normalize()
    y = z.cross(x)
    return App.Placement(o, App.Rotation(x, y, z, 'ZXY')).toMatrix()

def shell_surface(s, at):
    k = s['kind']
    if k == 'bspline':
        b = Part.BSplineSurface()
        poles = [[vec(p) + at for p in row] for row in s['poles']]
        b.buildFromPolesMultsKnots(poles, s['uMults'], s['vMults'], s['uKnots'], s['vKnots'], False, False,
                                   s['uDegree'], s['vDegree'], s.get('weights'))
        return b
    if k == 'plane':
        g = Part.Plane()
    elif k == 'cone':
        if abs(s['angle']) < 1e-12:
            g = Part.Cylinder()
            g.Radius = s['radius']
        else:
            r, a = s['radius'], s['angle']
            g = Part.Cone(V(0, 0, 0), V(0, 0, 1), r, r + math.tan(a))
    elif k == 'sphere':
        g = Part.Sphere()
        g.Radius = s['radius']
    elif k == 'torus':
        g = Part.Toroid()
        # each radius set so that the major one stays the larger
        if s['major'] > g.MinorRadius:
            g.MajorRadius = s['major']
            g.MinorRadius = s['minor']
        else:
            g.MinorRadius = s['minor']
            g.MajorRadius = s['major']
    else:
        raise ValueError('shell: unknown surface ' + k)
    g.transform(frame_matrix(s['frame'], at))
    return g

def shell_curve(c, at):
    k = c['kind']
    if k == 'line':
        return None
    if k == 'conic':
        r1, r2 = c['radius1'], c['radius2']
        if abs(r1 - r2) < 1e-12:
            g = Part.Circle()
            g.Radius = r1
        else:
            # the major radius along x
            major, minor = max(r1, r2), min(r1, r2)
            g = Part.Ellipse(V(major, 0, 0), V(0, minor, 0), V(0, 0, 0))
            if r1 < r2:
                g.rotate(App.Placement(V(), App.Rotation(V(0, 0, 1), 90)))
        g.transform(frame_matrix(c['frame'], at))
        return g
    b = Part.BSplineCurve()
    b.buildFromPolesMultsKnots([vec(p) + at for p in c['poles']], c['mults'], c['knots'], False, c['degree'], c.get('weights'))
    return b

def shell_edge(curve, a, b, reversed_):
    """The edge from a to b on the curve (a line when None), the other way round when reversed_"""
    pa, pb = (b, a) if reversed_ else (a, b)
    if curve is None:
        return Part.LineSegment(pa, pb).toShape()
    if (pa - pb).Length < 1e-9:
        if curve.isPeriodic():
            ua = curve.parameter(pa)
            ub = ua + curve.period()
        else:
            ua, ub = curve.FirstParameter, curve.LastParameter
    else:
        ua, ub = curve.parameter(pa), curve.parameter(pb)
        if curve.isPeriodic():
            while ub <= ua + 1e-12:
                ub += curve.period()
        elif curve.isClosed() and ub <= ua + 1e-12:
            # a closed curve, not periodic: from its end, or to it
            first, last = curve.FirstParameter, curve.LastParameter
            close = (last - first) * 1e-9
            if abs(ua - last) <= close:
                ua = first
            elif abs(ub - first) <= close:
                ub = last
    e = curve.toShape(ua, ub)
    return e.reversed() if reversed_ else e

def shell_opposite(a, b):
    """Whether the edges go between the same ends the other way, through the same middle"""
    def ends(e):
        v = [e.firstVertex(True).Point, e.lastVertex(True).Point]
        return v if e.Orientation == 'Forward' else v[::-1]

    def middle(e):
        return e.valueAt((e.FirstParameter + e.LastParameter) / 2)

    (a0, a1), (b0, b1) = ends(a), ends(b)
    tolerance = 1e-6
    return (a0 - b1).Length < tolerance and (a1 - b0).Length < tolerance and \
        (middle(a) - middle(b)).Length < tolerance


def shell_wire(edges):
    """The wire of the edges, end to end: their vertices take the gaps between them as their tolerance, as in the
    OCCT kernel, the ends of an edge being where its curve passes, not quite the points of the STEP file"""
    gap = 0
    for a, b in zip(edges, edges[1:] + edges[:1]):
        gap = max(gap, min((p - q).Length for p in (a.firstVertex(True).Point, a.lastVertex(True).Point)
                           for q in (b.firstVertex(True).Point, b.lastVertex(True).Point)))
    if gap > 1e-7:
        for e in edges:
            e.fixTolerance(gap * 1.01, Part.Vertex)
    return Part.Wire(edges)


def shell_face(f, at):
    """A face of a shell on its surface, bounded by its loops, fixed by ShapeFix_Face"""
    surface = shell_surface(f['surface'], at)
    wires = []
    built = []
    for l in f['loops']:
        p = vec(l['start']) + at
        edges = []
        for e in l['edges']:
            to = vec(e['to']) + at
            edge = shell_edge(shell_curve(e['curve'], at), p, to, e['reversed'])
            # the seam of a closed surface: the same edge, both ways
            seam = next((b for b in built if shell_opposite(b, edge)), None)
            edge = edge if seam is None else seam.reversed()
            built.append(edge)
            edges.append(edge)
            p = to
        wires.append(shell_wire(edges))
    def bounded(wire):
        made = Part.Face(surface, wire)
        made.validate()
        return made

    # the outer loop bounds the largest face, the others are cut in it: FreeCAD fails on a face made of them all,
    # with B-splines on a closed surface
    faces = [bounded(w) for w in wires]
    outer = max(range(len(wires)), key=lambda i: faces[i].Area)
    face = faces[outer]
    if len(wires) > 1:
        face.cutHoles([w for i, w in enumerate(wires) if i != outer])
        face.validate()
    if not f['sameSense']:
        face.reverse()
    return face


def shell_solid(faces, at):
    """The solid of the faces of a shell (see Shell of the DSL), moved by at: the faces are sewn, as by the OCCT kernel"""
    made = []
    for i, f in enumerate(faces):
        try:
            made.append(shell_face(f, at))
        except Exception as e:
            raise ValueError('shell: face %d (%s): %s' % (i + 1, f['surface']['kind'], e))
    shell = Part.Shell(made).copy()
    shell.sewShape()
    solid = Part.Solid(shell)
    if solid.Volume < 0:
        solid.complement()
    return solid


# ---------------------------------------------------------------------------------------------------------------------
# Sketches
# ---------------------------------------------------------------------------------------------------------------------

def flat(v):
    return V(v.x, v.y, 0)


def sketch_geometry(edge):
    """The sketch geometry of an edge in the sketch coordinates, None for an edge too short"""
    if edge.Length < 1e-9:
        return None
    c = edge.Curve
    f, l = edge.ParameterRange
    if isinstance(c, Part.Line):
        return Part.LineSegment(flat(edge.valueAt(f)), flat(edge.valueAt(l)))
    if isinstance(c, Part.Circle):
        if edge.isClosed():
            return Part.Circle(flat(c.Center), V(0, 0, 1), c.Radius)
        a, m, b = flat(edge.valueAt(f)), flat(edge.valueAt((f + l) / 2)), flat(edge.valueAt(l))
        arc = Part.ArcOfCircle(a, m, b)
        # the arcs of a sketch turn counterclockwise
        return Part.ArcOfCircle(b, m, a) if arc.Axis.z < 0 else arc
    if isinstance(c, Part.Ellipse) and edge.isClosed():
        center = flat(c.Center)
        x = unit(flat(c.XAxis))
        return Part.Ellipse(center + x * c.MajorRadius, center + V(-x.y, x.x, 0) * c.MinorRadius, center)
    spline = c.toBSpline(f, l)
    poles = spline.getPoles()
    for i, p in enumerate(poles):
        spline.setPole(i + 1, flat(p))
    return spline


def add_edges(model, sketch, edges, chain):
    """Add edges, in the sketch coordinates, to a sketch, fully constrained as they are: their ends joined by coincident
    constraints when they follow each other (chain True), the ends and the centers of the circles symmetric to each
    other (or to those of the sketch) about the axes or the origin, the lines horizontal or vertical, the positions of
    the other ends and centers from the origin, the radii (equal for the mirrored circles and arcs), or a center for
    the half circles; the curves of other kinds blocked. No constraints with chain None."""
    geometries = [g for g in (sketch_geometry(e) for e in edges) if g is not None]
    if not geometries:
        return []
    # all at once: the sketch is solved at each call
    ids = sketch.addGeometry(geometries, False)
    if chain is None or len(geometries) > MAX_CONSTRAINED:
        return ids
    C = Sketcher.Constraint
    circles = [(i, g) for i, g in zip(ids, geometries) if isinstance(g, Part.Circle)]
    arcs = [(i, g) for i, g in zip(ids, geometries) if isinstance(g, Part.ArcOfCircle)]
    first = len(sketch.Constraints)
    if len(sketch.Geometry) > MAX_DIMENSIONED:
        # the radii and the junctions only, which are not redundant
        vertices = junctions(ids, geometries, chain)
        sketch.addConstraint([C('Radius', i, g.Radius) for i, g in circles + arcs] + coincidences(vertices))
    else:
        existing = sketch_points(sketch.Geometry[:ids[0]])
        constraints, twins = positions(ids, geometries, chain, existing)
        fixed = constraints + [C('Equal', twins[i], i) if i in twins else C('Radius', i, g.Radius)
                               for i, g in circles]
        # the ends of an arc fixed, its center is on their bisector
        arc_twins = mirrored_arcs(arcs, [(i, g) for i, g in enumerate(sketch.Geometry[:ids[0]])
                                         if isinstance(g, Part.ArcOfCircle)])
        bisected = [arc_constraints(i, g, arc_twins.get(i)) for i, g in arcs]
        sketch.addConstraint(fixed + [b[0] for b in bisected])
        if sketch.solve() != 0:
            # dependent constraints, not expected: as many of them as the solver accepts, slow
            sketch.delConstraints(list(range(first, len(sketch.Constraints))), False)
            for c in fixed:
                add_independent(sketch, [c])
            for b in bisected:
                add_independent(sketch, b)
    for k in range(first, len(sketch.Constraints)):
        c = sketch.Constraints[k]
        if c.Type in DIMENSIONS:
            model.bindings.append((sketch, 'Constraints[%d]' % k, c.Value))
    return ids


def arc_constraints(i, g, twin=None):
    """The constraints fixing an arc whose ends are fixed, the best first: its radius (equal to that of twin, the arc
    it mirrors, if any), or for a half circle (whose radius gives the center but moves nothing at first order) the
    coordinate of its center along its bisector"""
    C = Sketcher.Constraint
    chord = g.EndPoint - g.StartPoint
    along_x = C('DistanceX', i, 3, g.Center.x)
    along_y = C('DistanceY', i, 3, g.Center.y)
    # the bisector is normal to the chord
    center = [along_y, along_x] if abs(chord.x) > abs(chord.y) else [along_x, along_y]
    radius = C('Radius', i, g.Radius) if twin is None else C('Equal', twin, i)
    # within 10 degrees of a half circle
    if chord.Length > 2 * g.Radius * math.cos(math.radians(5)):
        return center + [radius]
    return [radius] + center


def add_independent(sketch, candidates):
    """Add the first of the candidate constraints that the others of the sketch do not imply, if any"""
    for c in candidates:
        k = sketch.addConstraint(c)
        if sketch.solve() == 0:
            return True
        sketch.delConstraint(k)
    return False


# The symmetries looked for in the sketches: the mirror of a point, and the last arguments of the Symmetric constraint
SYMMETRIES = (
    # about the vertical axis (V_Axis), the horizontal axis (H_Axis), the origin (the root point)
    (lambda x, y: (-x, y), (-2,)),
    (lambda x, y: (x, -y), (-1,)),
    (lambda x, y: (-x, -y), (-1, 1)),
)


class PointIndex:
    """Points of a sketch, (id, pos, geometry), found by their position"""

    def __init__(self, points):
        self.points = points
        self.cells = {}
        for k, (i, pos, g) in enumerate(points):
            p = geometry_point(g, pos)
            self.cells.setdefault(self.cell(p.x, p.y), []).append(k)

    @staticmethod
    def cell(x, y):
        return round(x / COINCIDENCE / 10), round(y / COINCIDENCE / 10)

    def find(self, x, y):
        """The index of the point at (x, y), None if none"""
        for k in self.cells.get(self.cell(x, y), []):
            i, pos, g = self.points[k]
            p = geometry_point(g, pos)
            if abs(p.x - x) < COINCIDENCE and abs(p.y - y) < COINCIDENCE:
                return k
        return None


def sketch_points(geometries):
    """The ends of the lines and arcs and the centers of the circles of a sketch, (id, pos, geometry)"""
    points = []
    for i, g in enumerate(geometries):
        if isinstance(g, Part.Circle):
            points.append((i, 3, g))
        elif isinstance(g, (Part.LineSegment, Part.ArcOfCircle)):
            points += [(i, 1, g), (i, 2, g)]
    return points


def same_radius(g, h):
    return abs(g.Radius - h.Radius) < COINCIDENCE


def mirrored_arcs(arcs, existing):
    """The arc each arc of arcs mirrors (one of existing, or an arc before it) about an axis or the origin, the same
    radius, by id"""
    twins = {}
    for n, (i, g) in enumerate(arcs):
        for j, h in existing + arcs[:n]:
            if same_radius(g, h) and any(
                    (V(*mirror(h.Center.x, h.Center.y), 0) - g.Center).Length < COINCIDENCE for mirror, _ in SYMMETRIES):
                twins[i] = j
                break
    return twins


def positions(ids, geometries, chain, existing=()):
    """The constraints fixing the ends of the geometries and the centers of the circles where they are: coincident
    junctions, the points symmetric to each other, or to the existing points of the sketch, about the axes or the
    origin, the horizontal and vertical lines, then the x and y of each group of points they do not tie yet; the curves
    other than lines and circles blocked
    :return: The constraints, and the circle each circle mirrors with the same radius, by id"""
    C = Sketcher.Constraint
    blocked = [i for i, g in zip(ids, geometries)
               if not isinstance(g, (Part.LineSegment, Part.Circle, Part.ArcOfCircle))]
    vertices = junctions(ids, geometries, chain)
    constraints = [C('Block', i) for i in blocked] + coincidences(vertices)
    vertex_of = {(i, pos): k for k, v in enumerate(vertices) for i, pos, _ in v}
    # the centers of the circles are points too
    points = vertices + [[(i, 3, g)] for i, g in zip(ids, geometries) if isinstance(g, Part.Circle)]
    xs, ys = Groups(len(points)), Groups(len(points))
    for k, v in enumerate(points):
        if any(i in blocked for i, _, _ in v):
            xs.claim(k)
            ys.claim(k)
    twins = {}
    # the symmetric points tie the x and y of their groups: with the points of this contour, then with those fixed
    index = PointIndex([v[0] for v in points])
    for k, v in enumerate(points):
        i, pos, g = v[0]
        p = geometry_point(g, pos)
        for mirror, about in SYMMETRIES:
            m = index.find(*mirror(p.x, p.y))
            if m is None or m == k or (pos == 3) != (points[m][0][1] == 3) or \
                    not (xs.can_union(k, m) and ys.can_union(k, m)):
                continue
            # two ends of the same geometry would only be tied by one equation: ends of others at the same points
            pair = next(((a, b) for a in v for b in points[m] if a[0] != b[0]), None)
            if pair is None:
                continue
            xs.union(k, m)
            ys.union(k, m)
            (i, pos, g), (j, jpos, h) = pair
            constraints.append(C('Symmetric', i, pos, j, jpos, *about))
            if pos == 3 and same_radius(g, h):
                twins[j] = i
    fixed = PointIndex(list(existing))
    for k, v in enumerate(points):
        i, pos, g = v[0]
        p = geometry_point(g, pos)
        for mirror, about in SYMMETRIES:
            e = fixed.find(*mirror(p.x, p.y))
            if e is None or (pos == 3) != (existing[e][1] == 3) or not (xs.free(k) and ys.free(k)):
                continue
            xs.claim(k)
            ys.claim(k)
            j, jpos, h = existing[e]
            constraints.append(C('Symmetric', j, jpos, i, pos, *about))
            if pos == 3 and isinstance(h, (Part.Circle, Part.ArcOfCircle)) and same_radius(g, h) and i not in twins:
                twins[i] = j
            break
    for i, g in zip(ids, geometries):
        if isinstance(g, Part.LineSegment):
            a, b = vertex_of[(i, 1)], vertex_of[(i, 2)]
            d = g.EndPoint - g.StartPoint
            if abs(d.y) < ALIGNMENT * d.Length:
                if ys.union(a, b):
                    constraints.append(C('Horizontal', i))
            elif abs(d.x) < ALIGNMENT * d.Length and xs.union(a, b):
                constraints.append(C('Vertical', i))
    for k, v in enumerate(points):
        i, pos, g = v[0]
        p = geometry_point(g, pos)
        if xs.claim(k):
            constraints.append(C('DistanceX', i, pos, p.x))
        if ys.claim(k):
            constraints.append(C('DistanceY', i, pos, p.y))
    return constraints, twins


class Groups:
    """Union-find of the points of a sketch whose x (or y) are tied, equal or opposite, each group fixed once"""

    def __init__(self, n):
        self.parent = list(range(n))
        self.fixed = [False] * n

    def root(self, k):
        while self.parent[k] != k:
            self.parent[k] = self.parent[self.parent[k]]
            k = self.parent[k]
        return k

    def can_union(self, a, b):
        """Whether the groups of a and b are distinct, and not both fixed"""
        a, b = self.root(a), self.root(b)
        return a != b and not (self.fixed[a] and self.fixed[b])

    def free(self, k):
        return not self.fixed[self.root(k)]

    def union(self, a, b):
        """Tie the groups of a and b, False when they are tied already, or both fixed"""
        if not self.can_union(a, b):
            return False
        a, b = self.root(a), self.root(b)
        self.parent[b] = a
        self.fixed[a] = self.fixed[a] or self.fixed[b]
        return True

    def claim(self, k):
        """Fix the group of k, False when it is fixed already"""
        r = self.root(k)
        if self.fixed[r]:
            return False
        self.fixed[r] = True
        return True


def geometry_point(g, pos):
    """The start (pos 1), end (pos 2) or center (pos 3) point of a sketch geometry"""
    return g.StartPoint if pos == 1 else g.EndPoint if pos == 2 else g.Center


def is_closed(g):
    return isinstance(g, (Part.Circle, Part.Ellipse)) or (g.StartPoint - g.EndPoint).Length < COINCIDENCE


def junctions(ids, geometries, chain):
    """The ends of the open geometries, grouped by the point they are at when chain: lists of (id, pos, geometry)"""
    vertices = []
    for i, g in zip(ids, geometries):
        if is_closed(g):
            continue
        for pos in (1, 2):
            p = geometry_point(g, pos)
            for v in vertices if chain else []:
                if (geometry_point(v[0][2], v[0][1]) - p).Length < COINCIDENCE:
                    v.append((i, pos, g))
                    break
            else:
                vertices.append([(i, pos, g)])
    return vertices


def coincidences(vertices):
    return [Sketcher.Constraint('Coincident', v[0][0], v[0][1], i, pos) for v in vertices for i, pos, _ in v[1:]]


def to_local(edges, pl):
    m = pl.inverse().toMatrix()
    local = []
    for e in edges:
        e = e.copy()
        e.transformShape(m)
        local.append(e)
    return local


def make_wire(edges):
    try:
        return Part.Wire(edges)
    except Part.OCCError:
        return Part.Wire(Part.__sortEdges__(edges))


def font_file(font, bold, italic):
    """The file of a font: font itself when it is a path, else the file fontconfig finds for the font name"""
    if '/' in font or '\\' in font:
        return font
    pattern = font + (':bold' if bold else '') + (':italic' if italic else '')
    try:
        found = subprocess.run(['fc-match', '-f', '%{family}|%{file}', pattern], capture_output=True,
                               text=True).stdout.strip()
    except OSError:
        raise ValueError('font not found: %s (fc-match finds the font names, else give a font file)' % font)
    families, _, file_name = found.partition('|')
    # fc-match falls back to a default font for unknown names, the aliases excepted
    def key(name):
        return name.replace(' ', '').lower()
    if not file_name or (font not in ('sans-serif', 'serif', 'monospace') and
                         key(font) not in [key(f) for f in families.split(',')]):
        raise ValueError('font not found: %s' % font)
    return file_name


def cap_height(font):
    """The height of an M of font, for a font size (em) of 1: a ShapeString makes its Size the height of the capitals
    (of an M), the DSL and OCCT the font size. 1 when fontTools cannot read the font."""
    try:
        from fontTools.ttLib import TTFont
        from fontTools.pens.boundsPen import BoundsPen
        f = TTFont(font, fontNumber=0)
        glyphs = f.getGlyphSet()
        pen = BoundsPen(glyphs)
        glyphs[f.getBestCmap()[ord('M')]].draw(pen)
        return pen.bounds[3] / f['head'].unitsPerEm
    except Exception:
        return 1.0


# ---------------------------------------------------------------------------------------------------------------------
# Models
# ---------------------------------------------------------------------------------------------------------------------

class FaceRef:
    """The face sketches are drawn on, and that fillet() and hollowedSolid() use: a planar face of a feature, the
    default plane (normal to the direction, through the origin), or a feature whose shape is the face (toFace, plate)"""

    def __init__(self, shape=None, owner=None, surface=None, feature=None):
        self.shape = shape
        self.owner = owner
        self._surface = surface
        self.feature = feature

    def face_shape(self):
        if self.shape is not None:
            return self.shape
        if self.feature is not None:
            self.feature.Document.recompute()
            return self.feature.Shape.Faces[0]
        return None

    def surface(self):
        if self._surface is not None:
            return self._surface
        return self.face_shape().Surface

    def normal(self, u, v):
        f = self.face_shape()
        return f.normalAt(u, v) if f is not None else self._surface.normal(u, v)

    def sub_name(self):
        """FaceN of the face in its owner, None if it is not the face of a feature"""
        if self.owner is None:
            return None
        for i, f in enumerate(self.owner.Shape.Faces):
            if f.isSame(self.shape):
                return 'Face%d' % (i + 1)
        return None


class Model:
    """A model being built, the FreeCAD counterpart of a CadDslVisitor"""

    def __init__(self):
        self.doc = App.newDocument('Model')
        self.shape = None
        # the solid each cut, fuse or common being built works on, see begin_boolean
        self.bool_bases = []
        self.face = None
        # Face picked by visitFace
        self.selected = None
        # Features of the contours drawn since the last prism (makeWires), and the sketch drawn on
        self.profile = []
        self.sketch = None
        # Texts and SVG drawings of the current sketch (drawnShapes)
        self.drawn = []
        self.current_surface = None
        self.section_surface = None
        self.section_wires = []
        self.from_stack = []
        self.from2d = (0.0, 0.0)
        self.direction = V(0, 0, 1)
        self.direction_normal = None
        self.pt00 = None
        self.open2d = []
        self.open3d = []
        self.closed2d = []
        self.bool_shapes = [[]]
        self.pattern_starts = []
        # (feature, property path, number) of the numbers given to the features, see bind_params
        self.bindings = []
        self.helix = None
        self.wing_sections = []
        self.plate = None
        self.saved = None

    @property
    def from_vec(self):
        return self.from_stack[-1] if self.from_stack else V(0, 0, 0)

    # features

    def add(self, type_name, name):
        return self.doc.addObject(type_name, name)

    def num(self, obj, prop, value):
        setattr(obj, prop, value)
        self.bindings.append((obj, prop, value))

    def place(self, obj, pl):
        obj.Placement = pl
        for c in ('x', 'y', 'z'):
            self.bindings.append((obj, 'Placement.Base.' + c, getattr(pl.Base, c)))

    def ax2(self):
        """Placement of gp_Ax2(fromVec, direction[, normal]): its x direction the normal given with the direction, else
        that of a plane of normal direction"""
        x = self.direction_x()
        if x is not None:
            return placement(self.from_vec, x, unit(self.direction).cross(x))
        frame = frame_of(Part.Plane(V(0, 0, 0), self.direction))
        return App.Placement(self.from_vec, frame.Rotation)

    def primitive(self, obj):
        self.bool_shapes[-1].append(obj)
        if self.shape is None:
            self.shape = obj
        return obj

    def boolean(self, type_name, shapes):
        unique = []
        for s in shapes:
            if s is not None and s not in unique:
                unique.append(s)
        if len(unique) == 1:
            return unique[0]
        o = self.add(type_name, type_name.split('::Multi')[-1])
        o.Shapes = unique
        o.Refine = False
        return o

    def cut(self, base, tool):
        o = self.add('Part::Cut', 'Cut')
        o.Base = base
        o.Tool = tool
        o.Refine = False
        return o

    def moved_copy(self, obj, pl):
        """Copy of obj moved by pl (a compound: Part::Mirroring ignores the placement of a link)"""
        o = self.add('Part::Compound', obj.Name + 'Moved')
        o.Links = [obj]
        self.place(o, pl)
        return o

    def static(self, shape, name):
        o = self.add('Part::Feature', name)
        o.Shape = shape
        return o

    def recompute(self):
        self.doc.recompute()

    def current_shape(self):
        self.recompute()
        return self.shape.Shape

    # contours

    def sketch_for(self, pl, drawn=False):
        """Sketch on the plane of pl: the one being drawn when it is on this plane, else a new one"""
        if not drawn and self.sketch is not None and coplanar(self.sketch.Placement, pl):
            return self.sketch
        s = self.add('Sketcher::SketchObject', 'Sketch')
        self.place(s, pl)
        if drawn:
            self.drawn.append(s)
        else:
            self.sketch = s
            self.profile.append(s)
        return s

    def add_contour(self, edges, frame, chain=True, drawn=False):
        """Add a contour of global edges: to a sketch when frame (its plane) is given, else as a wire feature"""
        if frame is None:
            o = self.static(make_wire(edges), 'Wire')
            (self.drawn if drawn else self.profile).append(o)
            return o
        s = self.sketch_for(frame, drawn)
        add_edges(self, s, to_local(edges, s.Placement), chain)
        return s

    def surface_contour(self, curves, surface, chain=True):
        edges = [c.toShape(surface) for c in curves]
        if isinstance(surface, Part.Plane):
            return self.add_contour(edges, frame_of(surface), chain)
        return self.add_contour(edges, None)

    def wire2d_curves(self):
        start = self.from2d or (0.0, 0.0)
        curves = []
        for s in self.open2d:
            if not (isinstance(s, Edge2d) and s.to == start):
                curves.append(open_geom(s, start))
            start = s.to
        self.open2d = []
        return curves

    def edges3d(self):
        start = self.from_vec
        edges = []
        for kind, to, extra in self.open3d:
            if kind == 'edge':
                if (to - start).Length > 0:
                    edges.append(Part.LineSegment(start, to).toShape())
            elif kind == 'arc':
                edges.append(Part.ArcOfCircle(start, extra, to).toShape())
            else:
                edges.append(extra)
            start = to
        self.open3d = []
        return edges

    def wire3d(self):
        edges = self.edges3d()
        plane = make_wire(edges).findPlane()
        self.add_contour(edges, frame_of(plane) if plane is not None else None)

    def default_face(self):
        if self.face is None:
            self.face = FaceRef(surface=Part.Plane(V(0, 0, 0), self.direction))

    # ICadDslVisitor

    def visitFrom3d(self, pos):
        self.from_stack.append(vec(pos))

    def visitFromEnd3d(self, pos):
        self.default_face()
        self.current_surface = self.face.surface()
        if self.open3d:
            self.wire3d()
        if self.from_stack:
            self.from_stack.pop()

    def visitFrom2d(self, pos):
        if pos is not None and self.face is not None and self.face is self.selected \
                and isinstance(self.face.surface(), Part.Plane):
            pos = self.selected_face_params(pt(pos))
        self.start_from2d(pos)

    def start_from2d(self, pos):
        """Starts a 2D wire at pos, in the parameters of the surface"""
        if pos is not None:
            self.from2d = pt(pos)

    def selected_face_params(self, pos):
        """The parameters of the plane of the selected face at pos, (u, v) in the frame of the plane (Frame.ofPlane in
        the DSL): its origin the global origin projected on it, its x the global X projected (Y when its normal is close
        to X), its normal facing the direction of the selection"""
        surface = self.face.surface()
        normal = unit(surface.Axis)
        if normal.dot(self.direction) < 0:
            normal = normal * -1
        ref = V(1, 0, 0) if abs(normal.x) < 0.9 else V(0, 1, 0)
        x = unit(ref - normal * ref.dot(normal))
        y = normal.cross(x)
        origin = normal * surface.Position.dot(normal)
        return tuple(surface.parameter(origin + x * pos[0] + y * pos[1]))

    def visitFromEnd2d(self, pos):
        self.default_face()
        self.current_surface = self.face.surface()
        if self.open2d:
            self.surface_contour(self.wire2d_curves(), self.current_surface)
        for s in self.closed2d:
            self.surface_contour([closed_geom(s)], self.current_surface, chain=False)
        self.closed2d = []

    def visitBox(self, length, height, thickness):
        o = self.add('Part::Box', 'Box')
        self.num(o, 'Length', length)
        self.num(o, 'Width', height)
        self.num(o, 'Height', thickness)
        self.place(o, self.ax2())
        self.primitive(o)

    def visitShell(self, faces):
        self.primitive(self.static(shell_solid(faces, self.from_vec), 'Shell'))

    def visitSphere(self, radius, radian1, radian2):
        o = self.add('Part::Sphere', 'Sphere')
        self.num(o, 'Radius', radius)
        o.Angle1 = math.degrees(radian1)
        o.Angle2 = math.degrees(radian2)
        self.place(o, self.ax2())
        self.primitive(o)

    def visitCylinder(self, radius, height):
        o = self.add('Part::Cylinder', 'Cylinder')
        self.num(o, 'Radius', radius)
        self.num(o, 'Height', height)
        self.place(o, self.ax2())
        self.primitive(o)

    def visitCone(self, r1, r2, height):
        o = self.add('Part::Cone', 'Cone')
        self.num(o, 'Radius1', r1)
        self.num(o, 'Radius2', r2)
        self.num(o, 'Height', height)
        self.place(o, self.ax2())
        self.primitive(o)

    def visitTorus(self, torus_radius, ring_radius):
        o = self.add('Part::Torus', 'Torus')
        self.num(o, 'Radius1', torus_radius)
        self.num(o, 'Radius2', ring_radius)
        self.place(o, self.ax2())
        self.primitive(o)

    def visitImportStep(self, file_name):
        o = self.add('Part::Feature', 'Step')
        o.Shape = Part.read(file_name)
        # the placement of the file, if any, moved onto the current position
        o.Placement = self.ax2().multiply(o.Placement)
        self.primitive(o)

    def visitCut(self):
        self.begin_boolean()

    def visitCutEnd(self):
        def cut(base, tools):
            for tool in tools:
                base = self.cut(base, tool)
            return base
        self.end_boolean('cut', cut)

    def visitFuse(self):
        self.begin_boolean()

    def visitFuseEnd(self):
        self.end_boolean('fuse', lambda base, tools: self.boolean('Part::MultiFuse', [base] + tools))

    def visitCommon(self):
        self.begin_boolean()

    def visitCommonEnd(self):
        self.end_boolean('common', lambda base, tools: self.boolean('Part::MultiCommon', [base] + tools))

    def begin_boolean(self):
        """Opens the list of the solids of a cut, fuse or common, and takes out of its closure the solid it works on:
        the current solid at the root of a model, the last solid made in a closure, which it is called on"""
        shapes = self.bool_shapes[-1]
        if len(self.bool_shapes) > 1:
            base = shapes.pop() if shapes else None
        else:
            base = self.shape
            if base in shapes:
                shapes.remove(base)
        self.bool_bases.append(base)
        self.bool_shapes.append([])

    def end_boolean(self, operation, apply):
        """The result is the last solid of the closure around the operation, and the current solid at the root"""
        tools = self.bool_shapes.pop()
        result = self.bool_bases.pop()
        if tools:
            if result is None:
                if operation == 'cut':
                    raise RuntimeError('cut: no solid to cut')
                result, tools = tools[0], tools[1:]
            if tools:
                result = apply(result, tools)
        if result is not None:
            self.bool_shapes[-1].append(result)
            if len(self.bool_shapes) == 1:
                self.shape = result

    def visitFillet(self, radius):
        shape = self.current_shape()
        face = self.face.face_shape() if self.face is not None else None
        edges = (face if face is not None else shape).Edges
        o = self.add('Part::Fillet', 'Fillet')
        o.Base = self.shape
        o.Edges = [(i + 1, radius, radius) for i, e in enumerate(shape.Edges) if any(e.isSame(f) for f in edges)]
        self.replace_shape(o)

    def replace_shape(self, made):
        """made, from the current solid, replaces it as the last solid"""
        if self.shape in self.bool_shapes[-1]:
            self.bool_shapes[-1].remove(self.shape)
        self.bool_shapes[-1].append(made)
        self.shape = made

    def visitHollowedSolid(self, thickness):
        self.current_shape()
        sub = self.face.sub_name() if self.face is not None and self.face.owner is self.shape else None
        if sub is None:
            faces = [self.face.face_shape()] if self.face is not None and self.face.face_shape() is not None else []
            self.replace_shape(self.static(self.shape.Shape.makeThickness(faces, thickness, 0.001), 'Thickness'))
            return
        o = self.add('Part::Thickness', 'Thickness')
        o.Faces = (self.shape, [sub])
        self.num(o, 'Value', thickness)
        o.Mode = 'Skin'
        o.Join = 'Arc'
        self.replace_shape(o)

    def visitEllipse2d(self, direction, major, minor, rid):
        e = Ellipse2d(self.from2d, pt(direction), major, minor)
        constructions[rid] = e
        self.closed2d.append(e)
        return list(e.pos)

    def visitCircle2d(self, radius, reverse, rid):
        c = Circle2d(self.from2d, radius, reverse)
        constructions[rid] = c
        self.closed2d.append(c)
        return list(c.pos)

    def visitWireFromSurface(self):
        pass

    def visitWireFromSurfaceEnd(self):
        self.section_wires.append(self.surface_contour(self.wire2d_curves(), self.section_surface))
        if self.section_wires[-1] in self.profile:
            self.profile.remove(self.section_wires[-1])
        if self.sketch is self.section_wires[-1]:
            self.sketch = None
        # Only open shapes make the wire; closed ones were constructions for them
        self.closed2d = []

    def visitTrimmed(self, trimmed):
        self.open2d.append(construction(trimmed))

    def visitMirror(self, mirrored):
        self.open2d.append(construction(mirrored))

    def visitCylindricalSurface(self, radius):
        self.section_surface = Part.Cylinder(Part.Circle(self.from_vec, self.direction, radius))

    def visitClosedWire(self):
        self.start_from2d(list(self.from2d))

    def visitClosedWireEnd(self):
        self.visitFromEnd2d(list(self.from2d))

    def visitRemoveFromConstruction(self, to_remove):
        for c in [construction(d) for d in to_remove]:
            self.closed2d = [s for s in self.closed2d if s is not c]
            self.open2d = [s for s in self.open2d if s is not c]

    def visitAddToConstruction(self, to_add):
        for c in [construction(d) for d in to_add]:
            if not isinstance(c, (Circle2d, Ellipse2d)):
                self.open2d.append(c)

    def visitAdapt3d(self, trimmed, dir_x, dir_y):
        # as GeomAPI::To3d on the plane gp_Ax3(origin, dirX, dirY): normal dirX, x direction dirY
        frame = ax3(V(0, 0, 0), vec(dir_x), vec(dir_y))
        edge = construction(trimmed).geom().toShape(plane_frame(V(0, 0, 0), frame.Rotation.multVec(V(1, 0, 0)),
                                                                frame.Rotation.multVec(V(0, 1, 0))))
        self.open3d.append(('adapter', edge.valueAt(edge.LastParameter), edge))

    def last_shape(self):
        return self.bool_shapes[-1][-1] if self.bool_shapes[-1] else self.shape

    def visitSolidMirror(self, pos, direction, clone=True):
        s = self.last_shape()
        if s is not None:
            o = self.add('Part::Mirroring', 'Mirror')
            o.Source = s
            o.Base = vec(pos)
            for c in ('x', 'y', 'z'):
                self.bindings.append((o, 'Base.' + c, getattr(o.Base, c)))
            o.Normal = vec(direction)
            if clone:
                self.primitive(o)
            else:
                self.replace(o)

    def visitSolidScale(self, center, factor):
        s = self.last_shape()
        if s is not None:
            self.recompute()
            shape = s.Shape.copy()
            shape.scale(factor, vec(center))
            self.replace(self.static(shape, 'Scaled'))

    def replace(self, o):
        """o takes the place of the last solid, and of the current solid when it is the last one or there is none"""
        shapes = self.bool_shapes[-1]
        if not shapes:
            self.shape = o
        else:
            if shapes.pop() is self.shape:
                self.shape = o
            shapes.append(o)

    def moved(self, pl, clone):
        s = self.last_shape()
        if s is None:
            return
        o = self.moved_copy(s, pl)
        if clone and self.bool_shapes[-1]:
            self.bool_shapes[-1].append(o)
        else:
            self.replace(o)

    def visitSolidTranslate(self, distance):
        self.moved(App.Placement(vec(distance), App.Rotation()), False)

    def visitSolidRotate(self, pos, direction, angle, clone):
        self.moved(App.Placement(V(0, 0, 0), App.Rotation(vec(direction), math.degrees(angle)), vec(pos)), clone)

    def visitHelix(self, radius, pitch, height, end_radius):
        axis = unit(self.direction)
        radial = self.direction_x()
        if radial is None:
            radial = unit(V(0, 1, 0).cross(axis) if abs(axis.y) < 0.9 else V(0, 0, 1).cross(axis))
        o = self.add('Part::Helix', 'Helix')
        self.num(o, 'Pitch', abs(pitch))
        self.num(o, 'Height', height)
        self.num(o, 'Radius', radius)
        o.Angle = math.degrees(math.atan2(end_radius - radius, height))
        o.LocalCoord = 1 if pitch < 0 else 0
        self.place(o, placement(self.from_vec, radial, axis.cross(radial)))
        self.helix = (o, self.from_vec + radial * radius, radial, axis)

    def begin_profile(self, origin, dir_x, dir_y, start):
        """Start drawing a profile on the plane of origin "origin", whose 2D x and y go along dir_x and dir_y"""
        self.saved = (self.face, self.current_surface, self.profile, self.sketch, self.from2d)
        self.profile = []
        self.sketch = None
        self.face = FaceRef(surface=plane_frame(origin, dir_x, dir_y))
        self.start_from2d(start)

    def end_profile(self, what, start):
        """End the profile started by begin_profile, restore the drawing state and return the profile feature"""
        self.visitFromEnd2d(start)
        if not self.profile:
            raise ValueError('%s: nothing drawn' % what)
        profile = self.profile[0]
        self.face, self.current_surface, self.profile, self.sketch, self.from2d = self.saved
        return profile

    def visitHelixProfile(self, start):
        helix, origin, radial, axis = self.helix
        # Axial section plane through the start of the helix: x radial, y along the axis
        self.begin_profile(origin, radial, axis, start)

    def visitHelixProfileEnd(self, start):
        profile = self.end_profile('helix profile', start)
        o = self.add('Part::Sweep', 'Sweep')
        o.Sections = [profile]
        o.Spine = (self.helix[0], [])
        o.Solid = True
        o.Frenet = True
        self.primitive(o)

    def visitPath(self, start):
        self.from_stack.append(vec(start))

    def visitPathEnd(self, start):
        if not self.open3d:
            raise ValueError('path from %s: nothing drawn' % start)
        self.path = make_wire(self.edges3d())
        self.from_stack.pop()

    def visitPathWire(self, radius):
        # A circle square to the path at its start, swept with mitred bends
        edge = self.path.OrderedEdges[0]
        start = self.path.OrderedVertexes[0].Point
        forward = (edge.Vertexes[0].Point - start).Length < 1e-7
        tangent = edge.tangentAt(edge.FirstParameter) if forward else -edge.tangentAt(edge.LastParameter)
        circle = Part.Wire([Part.Circle(start, tangent, radius).toShape()])
        self.primitive(self.static(self.path.makePipeShell([circle], True, False, 1), 'PathWire'))

    def visitSpline(self, through):
        self.open2d.append(Spline2d([pt(p) for p in through]))

    def visitWing(self):
        self.wing_sections = []

    def visitWingSection(self, leading_edge, chord, twist, start):
        self.wing_section = (vec(leading_edge), chord, twist)
        # Unit chord profile on the XZ plane, scaled and placed afterward
        self.begin_profile(V(0, 0, 0), V(1, 0, 0), V(0, 0, 1), start)

    def visitWingSectionEnd(self, start):
        leading_edge, chord, twist = self.wing_section
        profile = self.end_profile('wing section', start)
        # scale to the chord, twist around the quarter chord (nose up), then move to the leading edge
        local = []
        for g in profile.Geometry:
            e = g.toShape()
            e.scale(chord, V(0, 0, 0))
            local.append(e)
        profile.deleteAllGeometry()
        self.bindings = [b for b in self.bindings if b[0] is not profile]
        add_edges(self, profile, local, True)
        profile.Placement = App.Placement(self.from_vec + leading_edge, App.Rotation()).multiply(
            App.Placement(V(0, 0, 0), App.Rotation(V(0, 1, 0), twist), V(chord / 4, 0, 0))).multiply(
            profile.Placement)
        self.wing_sections.append(profile)

    def visitWingEnd(self):
        if len(self.wing_sections) < 2:
            raise ValueError('wing: at least 2 sections expected, got %d' % len(self.wing_sections))
        o = self.add('Part::Loft', 'Wing')
        o.Sections = self.wing_sections
        o.MaxDegree = 8
        o.Solid = True
        o.Ruled = False
        self.wing_sections = []
        self.primitive(o)

    def visitPlate(self, options):
        self.plate = {'options': options, 'origin': self.from_vec, 'boundary': None, 'curves': [], 'points': []}

    def visitPlateCurve(self, start, boundary):
        if boundary and self.plate['boundary'] is not None:
            raise ValueError('plate: a single boundary expected')
        self.plate['drawing_boundary'] = boundary
        self.from_stack.append(vec(start) + self.plate['origin'])

    def visitPlateCurveEnd(self, start):
        if not self.open3d:
            raise ValueError('plate curve from %s: nothing drawn' % start)
        wire = self.static(make_wire(self.edges3d()), 'PlateCurve')
        self.from_stack.pop()
        if self.plate['drawing_boundary']:
            self.plate['boundary'] = wire
        else:
            self.plate['curves'].append(wire)

    def visitPlateThrough(self, point):
        p = vec(point) + self.plate['origin']
        o = self.add('Part::Vertex', 'PlatePoint')
        o.X, o.Y, o.Z = p.x, p.y, p.z
        self.plate['points'].append(o)

    def visitPlateEnd(self):
        plate = self.plate
        if plate['boundary'] is None:
            raise ValueError('plate: boundary expected')
        options = plate['options']

        def edges(o):
            return (o, tuple('Edge%d' % (i + 1) for i in range(len(o.Shape.Edges))))

        o = self.add('Surface::Filling', 'Plate')
        o.BoundaryEdges = [edges(plate['boundary'])]
        o.BoundaryOrder = [PLATE_C0] * len(plate['boundary'].Shape.Edges)
        if plate['curves']:
            o.UnboundEdges = [edges(c) for c in plate['curves']]
            o.UnboundOrder = [PLATE_C0] * sum(len(c.Shape.Edges) for c in plate['curves'])
        if plate['points']:
            o.Points = [(p, ('Vertex1',)) for p in plate['points']]
        o.Degree = options['degree']
        o.PointsOnCurve = options['pointsOnCurve']
        o.Iterations = options['iterations']
        o.Tolerance3d = options['tolerance']
        o.MaximumSegments = options['maxSegments']
        o.MaximumDegree = options['maxDegree']
        self.face = FaceRef(feature=o)
        self.profile = []
        self.sketch = None
        self.plate = None

    def visitCircularPattern(self):
        self.pattern_starts.append(len(self.bool_shapes[-1]))

    def visitCircularPatternEnd(self, count, axis):
        shapes = self.bool_shapes[-1]
        pattern = shapes[self.pattern_starts.pop():]
        for i in range(1, count):
            rotation = App.Placement(V(0, 0, 0), App.Rotation(vec(axis), 360.0 * i / count), self.from_vec)
            for s in pattern:
                shapes.append(self.moved_copy(s, rotation))

    def visitThruSection(self):
        self.section_wires = []

    def visitThruSectionEnd(self):
        if not self.section_wires:
            return
        o = self.add('Part::Loft', 'ThruSection')
        o.Sections = self.section_wires
        o.MaxDegree = 8
        o.Solid = True
        o.Ruled = False
        self.section_wires = []
        self.primitive(o)

    def visitFace(self, direction, position):
        direction, position = vec(direction), vec(position)
        best = -math.inf if position is None else math.inf
        self.direction = direction
        self.direction_normal = None
        shape = self.current_shape()
        for f in shape.Faces:
            surface = f.Surface
            if not isinstance(surface, Part.Plane):
                continue
            if position is None:
                origin = f.CenterOfMass
                z = origin.dot(direction)
            else:
                segment = Part.LineSegment(position, position + direction * 0.2).toShape()
                z, points, info = segment.distToShape(f)
                origin = points[0][1]
            if (position is None and z > best) or (position is not None and z < best):
                best = z
                self.pt00 = surface.value(0, 0)
                self.face = FaceRef(shape=f, owner=self.shape)
                self.selected = self.face
                if self.from_stack:
                    self.from_stack.pop()
                self.from_stack.append(origin)

    def visitCenter(self):
        self.from_stack.append(self.face.face_shape().CenterOfMass)
        # (u, v) of the origin on a plane, whatever the axes of its parameters: the sketch is drawn in them (frame_of)
        surface = self.face.surface()
        if isinstance(surface, Part.Plane):
            self.from2d = tuple(surface.parameter(self.from_vec))
        else:
            self.from2d = coords_projection(self.from_vec, self.direction, self.pt00 or V(0, 0, 0))

    def visitCenterEnd(self):
        self.from_stack.pop()

    def pen_on_face(self, u, v, angle):
        """Frame at (u, v) on the face: x along u turned by angle, z out of the face, so that it reads from outside"""
        surface = self.face.surface()
        p = surface.value(u, v)
        normal = unit(self.face.normal(u, v))
        du = surface.value(u + 1, v) - p
        return ax3(p, normal, App.Rotation(normal, math.degrees(angle)).multVec(du))

    def pen_position(self):
        """The last position in a 3D wire: the end of what was drawn, else its start"""
        return self.open3d[-1][1] if self.open3d else self.from_vec

    def start_contour(self, pos):
        """The pen lifted to pos, leaving the contour drawn, if it goes elsewhere, for another one from pos"""
        if self.open3d and (pos - self.pen_position()).Length > 1e-9:
            self.wire3d()
        if not self.open3d:
            if self.from_stack:
                self.from_stack.pop()
            self.from_stack.append(pos)

    def pen_3d(self, options):
        return ax3(self.pen_position(), vec(options['normal']), vec(options['direction']))

    def text(self, content, size, options, pen):
        import Draft
        font = font_file(options['font'], options['bold'], options['italic'])
        o = Draft.make_shapestring(content, font, size * cap_height(font))
        o.MakeFace = False
        o.Justification = '%s-%s' % ({'BOTTOM': 'Bottom', 'CENTER': 'Middle', 'TOP': 'Top'}[options['valign']],
                                     options['align'].capitalize())
        o.Placement = pen
        self.drawn.append(o)

    def visitText(self, content, size, options):
        self.default_face()
        u, v = self.from2d or (0.0, 0.0)
        self.text(content, size, options, self.pen_on_face(u, v, math.radians(options['angle'])))

    def visitText3d(self, content, size, options):
        self.text(content, size, options, self.pen_3d(options))

    def svg(self, contours, pen):
        s = self.add('Sketcher::SketchObject', 'Drawing')
        s.Placement = pen
        for c in contours:
            start = V(c['start'][0], c['start'][1], 0)
            edges = []
            for seg in c['segments']:
                to = V(seg[-2], seg[-1], 0)
                if seg[0] == 'L':
                    if (to - start).Length > 0:
                        edges.append(Part.LineSegment(start, to).toShape())
                elif seg[0] == 'A':
                    edges.append(Part.ArcOfCircle(start, V(seg[1], seg[2], 0), to).toShape())
                else:
                    bezier = Part.BezierCurve()
                    bezier.setPoles([start, V(seg[1], seg[2], 0), V(seg[3], seg[4], 0), to])
                    edges.append(bezier.toShape())
                start = to
            add_edges(self, s, edges, None)
        self.drawn.append(s)

    def visitSvg(self, contours, options):
        self.default_face()
        u, v = self.from2d or (0.0, 0.0)
        self.svg(contours, self.pen_on_face(u, v, math.radians(options['angle'])))

    def visitSvg3d(self, contours, options):
        self.svg(contours, self.pen_3d(options))

    def visitMove2d(self, to):
        self.from2d = (self.from2d[0] + to[0], self.from2d[1] + to[1])

    def visitMove3d(self, to):
        self.start_contour(self.pen_position() + vec(to))

    def visitTo2d(self, to):
        self.from2d = pt(to)

    def visitTo3d(self, to):
        self.start_contour(vec(to))

    def visitEdge2d(self, to):
        self.open2d.append(Edge2d(pt(to)))

    def visitEdge3d(self, to):
        self.open3d.append(('edge', vec(to), None))

    def visitArc2d(self, to, via):
        self.open2d.append(Arc2d(pt(to), pt(via)))

    def visitArc3d(self, to, via):
        self.open3d.append(('arc', vec(to), vec(via)))

    def visitToFace(self):
        self.contours_to_face()

    def visitToFaceFrom2d(self):
        self.contours_to_face()

    def contours_to_face(self):
        """The face bounded by the contours, texts and SVG drawings of the sketch, a face per outer contour"""
        sources = self.profile + self.drawn
        self.drawn = []
        if not sources:
            return
        o = self.add('Part::Face', 'Face')
        o.Sources = sources
        o.FaceMakerClass = FACE_MAKER
        self.face = FaceRef(feature=o)

    def face_feature(self):
        """The feature whose shape is the face, a copy of it for the face of a solid"""
        if self.face is None:
            raise ValueError('No face: draw a contour and call toFace() first')
        if self.face.feature is None:
            if self.face.shape is None:
                raise ValueError('No face: draw a contour and call toFace() first')
            self.face.feature = self.static(self.face.shape.copy(), 'Face')
        return self.face.feature

    def visitRevolution(self, start, direction, angle):
        o = self.add('Part::Revolution', 'Revolution')
        o.Source = self.face_feature()
        o.Base = vec(start)
        o.Axis = vec(direction)
        self.num(o, 'Angle', 360.0 if angle == 0 else math.degrees(angle))
        o.Solid = True
        o.FaceMakerClass = FACE_MAKER
        obj = o
        if self.from_vec.Length > 0:
            obj = self.moved_copy(o, App.Placement(self.from_vec, App.Rotation()))
        self.primitive(obj)
        # the face and its wires are consumed, as by a prism
        self.face = None
        self.profile = []
        self.sketch = None

    def visitPrism(self, direction, cut, draft=0.0):
        self.prism(vec(direction), cut, draft)

    def visitPrismHeight(self, height, cut, draft=0.0):
        self.prism(self.direction * height, cut, draft)

    def prism(self, direction, cut, draft=0.0):
        """draft in radians: the section narrows along direction for a positive one, the walls of the holes leaning
        the other way, as with the TaperAngle of an extrusion, positive when it widens"""
        base = self.face_feature()
        o = None
        if draft:
            base = self.circles_along_normal(base)
            o = self.drafted_loft(base, direction, draft, 'Hole' if cut else 'Prism')
        if o is None:
            o = self.extrusion(base, direction, draft, cut)
        shape = o
        if not cut and len(self.bool_shapes) > 1:
            # made in the closure of a boolean operation, the prism is one of its solids, as a box is: fused to the
            # current solid, a cut would remove it all, a common would keep it all
            self.face = None
            self.profile = []
            self.sketch = None
            self.primitive(o)
            return
        if self.shape is not None:
            shape = self.cut(self.shape, o) if cut else self.boolean('Part::MultiFuse', [self.shape, o])
            # the result replaces the solid it is made from, which stays the last solid
            if self.shape in self.bool_shapes[-1]:
                self.bool_shapes[-1].remove(self.shape)
            self.bool_shapes[-1].append(shape)
        self.face = None
        self.profile = []
        self.sketch = None
        self.shape = shape

    def extrusion(self, base, direction, draft, cut):
        o = self.add('Part::Extrusion', 'Hole' if cut else 'Prism')
        o.Base = base
        o.DirMode = 'Custom'
        o.Dir = unit(direction)
        self.num(o, 'LengthFwd', direction.Length)
        if draft:
            self.num(o, 'TaperAngle', -math.degrees(draft))
        o.Solid = True
        o.FaceMakerClass = FACE_MAKER
        return o

    def drafted_loft(self, base, direction, draft, name):
        """The prism with a draft as a loft, made edge by edge, when the face has only lines and arcs: the taper of an
        extrusion offsets its wires, which fails on some of them (e.g. with concentric arcs), even from one recompute
        to the next. None for other faces."""
        self.recompute()
        faces = base.Shape.Faces
        if not all(isinstance(e.Curve, (Part.Line, Part.Circle)) for f in faces for e in f.Edges):
            return None
        solids = [drafted_loft(f, direction, draft) for f in faces]
        return self.static(solids[0] if len(solids) == 1 else Part.makeCompound(solids), name)

    def circles_along_normal(self, feature):
        """feature, or a copy of its face whose full circles turn around its normal: the taper of an extrusion follows
        the axis of a circle, not the orientation of its wire, and a circle drawn on a face may turn the other way"""
        self.recompute()
        faces, turned = [], False
        for face in feature.Shape.Faces:
            normal = face.normalAt(0, 0)
            wires = []
            for w in face.Wires:
                c = w.Edges[0].Curve if len(w.Edges) == 1 and w.isClosed() else None
                if isinstance(c, Part.Circle) and c.Axis.dot(normal) < 0:
                    w = Part.Wire(Part.Circle(c.Center, normal, c.Radius).toShape())
                    turned = True
                wires.append(w)
            faces.append(Part.Face(face.Surface, wires))
        if not turned:
            return feature
        return self.static(faces[0] if len(faces) == 1 else Part.makeCompound(faces), 'Face')

    def visitDirection(self, axis, normal):
        self.direction = vec(axis)
        self.direction_normal = vec(normal)

    def direction_x(self):
        """The normal given with the direction, square to it, None if none"""
        if self.direction_normal is None:
            return None
        axis = unit(self.direction)
        return unit(self.direction_normal - axis * self.direction_normal.dot(axis))

    # results

    def result_shape(self):
        """The feature built so far (the last solid, or the face), None if none"""
        s = self.bool_shapes[-1][-1] if self.bool_shapes and self.bool_shapes[-1] else self.shape
        if s is None and self.face is not None:
            s = self.face.feature
        return s

    def check(self, result):
        if result is None:
            raise ValueError('Nothing built')
        self.recompute()
        check_document(self.doc)
        if result.Shape.isNull():
            raise ValueError('%s: empty shape' % result.Label)

    def display(self, file_name):
        if skipped(file_name, lambda: self.bindings):
            return
        if file_name is None:
            self.check(self.result_shape())
            return
        result = self.shape or (self.face.feature if self.face is not None else None)
        self.check(result)
        export(self.doc, result, result.Shape, file_name, self.bindings)

    def save(self, file_name):
        """Save the document, e.g. to show it in FreeCAD"""
        result = self.result_shape()
        self.check(result)
        save_document(self.doc, [result], file_name, self.bindings)


def check_document(doc):
    """Raise the features FreeCAD failed to build, with their inputs; the document is saved to look at them"""
    failed = [o for o in doc.Objects if 'Invalid' in o.State or 'Error' in o.State]
    if not failed:
        return
    import tempfile
    path = os.path.join(tempfile.mkdtemp(prefix='cad-dsl-'), doc.Name + '.FCStd')
    doc.saveAs(path)
    raise ValueError('FreeCAD failed to build %s; see %s' % (', '.join(
        '%s (%s of %s)' % (o.Label, ' '.join(st for st in o.State if st != 'Touched'),
                           ', '.join(i.Label for i in o.OutList)) for o in failed), path))


def export(doc, result, shape, file_name, bindings):
    ext = os.path.splitext(file_name)[1].lower()
    if ext in ('.step', '.stp'):
        shape.exportStep(file_name)
    elif ext == '.stl':
        shape.exportStl(file_name)
    elif ext in ('.brep', '.brp'):
        shape.exportBrep(file_name)
    elif ext in ('.iges', '.igs'):
        shape.exportIges(file_name)
    elif ext == '.fcstd':
        save_document(doc, [result], file_name, bindings, expressions(bindings))
    else:
        raise ValueError('%s: the FreeCAD kernel exports .step, .stl, .brep, .iges and .FCStd files, not images'
                         % file_name)


def alias(name):
    """The spreadsheet alias of a parameter: an identifier that is not a cell address"""
    a = re.sub(r'\W', '_', name)
    if not a or a[0].isdigit() or re.fullmatch(r'[A-Za-z]{1,3}[0-9]+', a):
        a = 'p_' + a
    return a


def param_expression(value, names=None):
    """The expression of the parameter equal to value (or to its opposite), None if none; among names if given"""
    if value == 0:
        return None
    for sign in (1, -1):
        for name, p in params.items():
            if (names is None or name in names) and abs(sign * value - p) <= 1e-9 * max(1.0, abs(p)):
                return ('Params.%s' if sign > 0 else '-Params.%s') % alias(name)
    return None


def binding_key(obj, path):
    return obj.Document.Name, obj.Name, path


def expressions(bindings):
    """The expressions of the numbers of bindings, saved to an FCStd file by display, by binding key: by sensitivity in
    the final run of a script run by FreeCadScript, else the parameter each is equal to. Records the numbers in the
    other runs of FreeCadScript."""
    values = [b[2] for b in bindings]
    s = sensitivity
    found = None
    if s is not None and s.mode is not None:
        if s.mode == 'final':
            found = s.expressions(len(s.values), values)
        s.values.append(values)
    if found is None:
        found = [param_expression(v) for v in values]
    return {binding_key(obj, path): e for (obj, path, _), e in zip(bindings, found)}


def params_sheet(doc):
    """The Params spreadsheet of doc, holding the parameters, created when missing"""
    sheet = doc.getObject('Params') or doc.addObject('Spreadsheet::Sheet', 'Params')
    for i, (name, value) in enumerate(params.items(), 1):
        sheet.set('A%d' % i, name)
        sheet.set('B%d' % i, repr(float(value)))
        sheet.setAlias('B%d' % i, alias(name))
    return sheet


def bind_params(doc, bindings, bound=None):
    """Write the parameters in the Params spreadsheet, and bind the numbers of the features of doc to them, with the
    expressions of bound (see expressions), by default those of the parameters they are equal to"""
    if not params:
        return
    if bound is None:
        bound = {binding_key(obj, path): param_expression(v) for obj, path, v in bindings}
    params_sheet(doc)
    doc.recompute()
    names = set(o.Name for o in doc.Objects)
    for obj, path, _ in bindings:
        expression = bound.get(binding_key(obj, path))
        if expression and obj.Document is doc and obj.Name in names:
            obj.setExpression(path, expression)
    doc.recompute()


def save_document(doc, visible, file_name, bindings, bound=None):
    """Save doc, showing only the visible features (None to keep the visibility as it is), its numbers bound to the
    parameters (see bind_params)"""
    bind_params(doc, bindings, bound)
    if visible is not None:
        for o in doc.Objects:
            if hasattr(o, 'Visibility'):
                o.Visibility = o in visible
    fit_view(doc)
    doc.saveAs(os.path.abspath(file_name))
    save_thumbnail(doc)


# Orientation of the isometric view of FreeCAD (x, y, z, w)
ISOMETRIC = (0.424708, 0.17592, 0.339851, 0.820473)
# Side of the thumbnail of a saved document, in pixels: the ThumbnailSize of FreeCAD by default
THUMBNAIL_SIZE = 256
THUMBNAIL_ENTRY = 'thumbnails/Thumbnail.png'
# The renderer of "Offscreen (new)" in the image preferences of FreeCAD; fitAll without animation, which needs the Qt
# event loop: the first one of a session would frame a scene of meters. The preferences are not saved (see
# cad_dsl_server.py)
App.ParamGet('User parameter:BaseApp/Preferences/View').SetString('SavePicture', 'QtOffscreenRenderer')
App.ParamGet('User parameter:BaseApp/Preferences/View').SetBool('UseNavigationAnimations', False)


def view_3d(doc):
    """The 3D view of doc, None without the GUI"""
    if not App.GuiUp:
        return None
    import FreeCADGui
    views = FreeCADGui.getDocument(doc.Name).mdiViewsOfType('Gui::View3DInventor')
    return views[0] if views else None


def fit_view(doc):
    """Show the visible features of doc in an isometric view, saved with it: the camera of a new view looks at the
    origin from the top, 4 mm high. The camera is set at once (viewIsometric animates, it needs the Qt event loop)."""
    view = view_3d(doc)
    if view is None:
        return
    r = App.Rotation(*ISOMETRIC)
    view.setCamera('OrthographicCamera { orientation %r %r %r %r }' % (r.Axis.x, r.Axis.y, r.Axis.z, r.Angle))
    view.fitAll()
    # the offscreen view is taller than wide, fitAll widens the camera for it: fitted to a square, as the thumbnail
    width, height = view.getSize()
    if width < height:
        try:
            camera = view.getCameraNode()
        except RuntimeError:
            # pivy built for another Coin than FreeCAD's: "No SWIG wrapped library loaded"
            return
        camera.height.setValue(camera.height.getValue() * width / height)


def has_gl_context():
    from PySide import QtGui
    return QtGui.QOpenGLContext().create()


def save_thumbnail(doc):
    """Write the view of doc as the thumbnail of its file. FreeCAD renders its thumbnail in the framebuffer of the
    view, which the offscreen platform has not, and writes its logo instead; the offscreen renderer has a GL context of
    its own, through the X display. Without one, the logo stays: the renderer would fail with an error Python cannot
    catch."""
    view = view_3d(doc)
    if view is None or not has_gl_context():
        return
    import tempfile
    import zipfile
    descriptor, image = tempfile.mkstemp(prefix='cad-dsl-', suffix='.png')
    os.close(descriptor)
    try:
        view.saveImage(image, THUMBNAIL_SIZE, THUMBNAIL_SIZE, 'Transparent')
        with open(image, 'rb') as f:
            thumbnail = f.read()
    finally:
        os.remove(image)
    # FreeCAD reads the entries of its files in order: they are copied as they are, the thumbnail replaced
    path = doc.FileName
    copy = path + '.part'
    with zipfile.ZipFile(path) as source, zipfile.ZipFile(copy, 'w') as target:
        target.comment = source.comment
        for entry in source.infolist():
            target.writestr(entry, thumbnail if entry.filename == THUMBNAIL_ENTRY else source.read(entry))
    os.replace(copy, path)


# ---------------------------------------------------------------------------------------------------------------------
# Assemblies
# ---------------------------------------------------------------------------------------------------------------------

class PartNode:
    """A part of an assembly: the result of a model"""

    def __init__(self, model, name, color):
        """color: [r, g, b, a] in [0, 1], a the alpha, None for the default one"""
        self.model = model
        self.obj = model.result_shape()
        if self.obj is None:
            raise ValueError('Empty part %s: build a solid before adding it to the assembly' % (name or ''))
        self.name = name
        self.color = color

    def shape(self):
        self.model.check(self.obj)
        return self.obj.Shape


class Assembly:
    """An assembly: an App::Part of links to the parts and sub-assemblies placed in it, copied in its document"""

    def __init__(self, name):
        self.doc = App.newDocument('Assembly')
        self.root = self.doc.addObject('App::Part', 'Assembly')
        self.root.Label = name or 'Assembly'
        self.sources = self.doc.addObject('App::DocumentObjectGroup', 'Sources')
        self.sources.Visibility = False
        self.links = []
        # handle of the part or assembly each link shows
        self.linked = []
        self.imported = {}
        self.placed = {}
        # the bindings of the parts and sub-assemblies copied, to their copies
        self.copied_bindings = []

    def visitPart(self, name, color, model):
        return register(PartNode(handles[model], name, color))

    def import_node(self, handle):
        """The copy of a part or an assembly in this document, made once"""
        if handle in self.imported:
            return self.imported[handle]
        node = handles[handle]
        source = node.obj if isinstance(node, PartNode) else node.root
        before = set(o.Name for o in self.doc.Objects)
        copy, copies = copy_with_placements(self.doc, source)
        bindings = node.model.bindings if isinstance(node, PartNode) else node.bindings(False)
        self.copied_bindings += [(copies[obj.Name], path, value) for obj, path, value in bindings
                                 if obj.Document is source.Document and obj.Name in copies]
        # the copies are hidden in the Sources group, the links show them (the links of a sub-assembly stay visible)
        copied = [o for o in self.doc.Objects if o.Name not in before and not o.getParentGeoFeatureGroup()]
        for o in copied:
            o.Visibility = False
        self.sources.addObjects(copied)
        if isinstance(node, PartNode):
            if node.name:
                copy.Label = node.name
            if node.color and App.GuiUp:
                copy.ViewObject.ShapeAppearance = (material(node.color),)
        self.imported[handle] = copy
        return copy

    def visitPlace(self, handle, location):
        target = self.import_node(handle)
        # the name of the part or assembly, numbered when it is placed several times; FreeCAD makes an identifier of
        # the internal name, unique (contact, contact001, ...). It would increment the number ending a name (M4 -> M5),
        # followed by _ then (M4_, M4_001)
        o = self.doc.addObject('App::Link', target.Label + ('_' if target.Label[-1:].isdigit() else ''))
        o.LinkedObject = target
        # the placement of the link applies after the one of its target: a part made of a single primitive (a box at a
        # position) keeps it, the link would else replace it
        o.LinkTransform = True
        self.placed[handle] = self.placed.get(handle, 0) + 1
        o.Label = target.Label if self.placed[handle] == 1 else '%s (%d)' % (target.Label, self.placed[handle])
        o.Placement = to_placement(location)
        self.root.addObject(o)
        self.links.append(o)
        self.linked.append(handle)

    def visitMove(self, component, location, frames):
        self.links[component].Placement = to_placement(location)

    def visitAnimation(self, frame_count, fps):
        pass

    def visitFaceFrame(self, handle, direction, position):
        return planar_face_frame(handles[handle].shape(), vec(direction), vec(position))

    def visitAxisFrame(self, handle, position):
        return cylinder_axis_frame(handles[handle].shape(), vec(position))

    def check(self):
        self.doc.recompute()
        check_document(self.doc)

    def bindings(self, split):
        """The numbers that a parameter can drive in the files saved by save: the positions of the links, and the
        numbers of the copies of the parts and sub-assemblies, or with split of the parts, in the order they are
        saved"""
        found = [] if split else list(self.copied_bindings)
        seen = set()
        for handle, link in zip(self.linked, self.links):
            node = handles[handle]
            if split and handle not in seen:
                seen.add(handle)
                found += node.model.bindings if isinstance(node, PartNode) else node.bindings(True)
            found += [(link, 'Placement.Base.' + c, getattr(link.Placement.Base, c)) for c in ('x', 'y', 'z')]
        return found

    def display(self, file_name, split=False):
        if skipped(file_name, lambda: self.bindings(split)):
            return
        self.check()
        if file_name is None:
            return
        if '%' in file_name:
            raise ValueError('%s: the FreeCAD kernel renders no animation frames' % file_name)
        ext = os.path.splitext(file_name)[1].lower()
        if ext in ('.step', '.stp'):
            # with the colors when the GUI has them
            if App.GuiUp:
                import ImportGui as exporter
            else:
                import Import as exporter
            exporter.export([self.root], file_name)
        elif ext == '.fcstd':
            self.save(file_name, split, expressions(self.bindings(split)))
        else:
            export(self.doc, self.root, Part.getShape(self.root), file_name, [])

    def save(self, file_name, split=False, bound=None):
        """Save the document, or with split the assembly and its parts in files linked to each other (see
        SplitSave), their numbers bound to the parameters (see bind_params)
        :return: The path of the file of the assembly"""
        self.check()
        if split:
            return SplitSave(file_name, bound).save(self)
        save_document(self.doc, None, file_name, self.bindings(False), bound)
        return os.path.abspath(file_name)


class SplitSave:
    """Save an assembly in a folder named as file_name, beside it: the assembly in a file named as file_name, each
    distinct part (each model) and sub-assembly in its own file, named as it, linked by relative paths. A part saves
    the document of its model; its color goes to the part, and to the links when a part of the same model has
    another one."""

    def __init__(self, file_name, bound=None):
        path = os.path.abspath(file_name)
        # expressions of the numbers, by binding key (see expressions); None for the parameters they are equal to
        self.bound = bound
        self.name = os.path.splitext(os.path.basename(path))[0]
        self.dir = os.path.join(os.path.dirname(path), self.name)
        os.makedirs(self.dir, exist_ok=True)
        self.used = set()
        # saved object by handle, and saved model by document
        self.saved = {}
        self.models = {}
        self.colors = {}
        self.docs = []

    def file(self, name):
        """A path in the folder, named after name, distinct from the others"""
        base = re.sub(r'[\\/:*?"<>|]', '_', name).strip() or 'part'
        candidate, i = base, 1
        while candidate.lower() in self.used:
            i += 1
            candidate = '%s_%d' % (base, i)
        self.used.add(candidate.lower())
        return os.path.join(self.dir, candidate + '.FCStd')

    def save(self, assembly):
        path = self.file(self.name)
        # an assembly is saved twice, without its links first: no backup of the first save
        preferences = App.ParamGet('User parameter:BaseApp/Preferences/Document')
        backup = preferences.GetBool('CreateBackupFiles', True)
        preferences.SetBool('CreateBackupFiles', False)
        try:
            self.assembly(assembly, path)
            return path
        finally:
            preferences.SetBool('CreateBackupFiles', backup)
            # the assemblies before the ones they link to; the models stay open, their handles do
            for doc in self.docs:
                App.closeDocument(doc.Name)

    def target(self, handle):
        """The saved object a link to the part or assembly of handle shows"""
        if handle in self.saved:
            return self.saved[handle]
        node = handles[handle]
        if isinstance(node, PartNode):
            target = self.part(node)
        else:
            target = self.assembly(node, self.file(node.root.Label))
        self.saved[handle] = target
        return target

    def part(self, node):
        doc = node.model.doc
        if doc.Name not in self.models:
            node.model.check(node.obj)
            if node.name:
                node.obj.Label = node.name
            if node.color and App.GuiUp:
                node.obj.ViewObject.ShapeAppearance = (material(node.color),)
            self.colors[node.obj.Name, doc.Name] = node.color
            save_document(doc, [node.obj], self.file(node.obj.Label), node.model.bindings, self.bound)
            self.models[doc.Name] = node.obj
        return node.obj

    def assembly(self, assembly, path):
        # both documents of a link are saved before it is made
        doc = App.newDocument('Assembly')
        self.docs.append(doc)
        doc.saveAs(path)
        root = doc.addObject('App::Part', 'Assembly')
        root.Label = assembly.root.Label
        for handle, link in zip(assembly.linked, assembly.links):
            target = self.target(handle)
            o = doc.addObject('App::Link', link.Name)
            o.LinkedObject = target
            o.LinkTransform = True
            o.Label = link.Label
            o.Placement = link.Placement
            self.bind_link(link, o)
            root.addObject(o)
            node = handles[handle]
            if isinstance(node, PartNode) and node.color and App.GuiUp and \
                    self.colors.get((target.Name, target.Document.Name)) != node.color:
                o.ViewObject.OverrideMaterial = True
                o.ViewObject.ShapeMaterial = material(node.color)
        doc.recompute()
        check_document(doc)
        fit_view(doc)
        doc.save()
        save_thumbnail(doc)
        return root


    def bind_link(self, link, o):
        """Bind the position of o, the copy of link, as that of link"""
        for c in ('x', 'y', 'z'):
            path = 'Placement.Base.' + c
            value = getattr(link.Placement.Base, c)
            expression = param_expression(value) if self.bound is None else self.bound.get(binding_key(link, path))
            if expression and params:
                params_sheet(o.Document)
                o.setExpression(path, expression)


def material(color):
    """The material of color [r, g, b, a] in [0, 1]"""
    return App.Material(DiffuseColor=tuple(color[:3]), Transparency=1 - color[3])


def copy_with_placements(doc, source):
    """Copy source and what it depends on into doc. The copies of the sketches lose their placement (their attacher
    resets it): it is set back, the sources found by a temporary label.
    :return: The copy of source, and the copies of the features with a placement, by name of their source"""
    sources = [source] + [o for o in source.OutListRecursive if hasattr(o, 'Placement')]
    labels = [o.Label for o in sources]
    for o in sources:
        o.Label = 'cad_dsl_copy_' + o.Name
    try:
        copy = doc.copyObject(source, True)
    finally:
        for o, label in zip(sources, labels):
            o.Label = label
    copied = {}
    for o, label in zip(sources, labels):
        copies = doc.getObjectsByLabel('cad_dsl_copy_' + o.Name)
        if copies:
            copies[0].Label = label
            if copies[0].Placement != o.Placement and not copies[0].ExpressionEngine:
                copies[0].Placement = o.Placement
            copied[o.Name] = copies[0]
    return copy, copied


def planar_face_frame(shape, direction, position):
    """[origin, normal] of the planar face of shape whose outward normal is direction: the farthest along it when
    position is None, else the closest to position, with the origin at position projected on it; None if none"""
    d = unit(direction)
    best = None
    for f in shape.Faces:
        surface = f.Surface
        if not isinstance(surface, Part.Plane):
            continue
        n = surface.Axis
        if f.Orientation == 'Reversed':
            n = -n
        if n.dot(d) < math.cos(math.pi / 180):
            continue
        if position is not None:
            score = -Part.Vertex(position).distToShape(f)[0]
        else:
            score = f.CenterOfMass.dot(d)
        if best is not None and score <= best[0]:
            continue
        origin = position - n * n.dot(position - surface.Position) if position is not None else f.CenterOfMass
        best = (score, origin, n)
    return None if best is None else xyz(best[1]) + xyz(best[2])


def cylinder_axis_frame(shape, position):
    """[origin, direction] of the axis of the cylindrical face of shape: the largest radius when position is None,
    else the closest to position; the direction points to +Z (else +Y, else +X), the origin is the start of the face
    along it, or position projected on the axis; None if none"""
    best = None
    eps = 1e-9
    for f in shape.Faces:
        c = f.Surface
        if not isinstance(c, Part.Cylinder):
            continue
        score = -Part.Vertex(position).distToShape(f)[0] if position is not None else c.Radius
        if best is not None and score <= best[0]:
            continue
        a = unit(c.Axis)
        d = a
        if d.z < -eps or (abs(d.z) <= eps and (d.y < -eps or (abs(d.y) <= eps and d.x < 0))):
            d = -d
        if position is not None:
            origin = c.Center + d * (position - c.Center).dot(d)
        else:
            umin, umax, vmin, vmax = f.ParameterRange
            e1 = c.Center + a * vmin
            e2 = c.Center + a * vmax
            origin = e1 if e1.dot(d) <= e2.dot(d) else e2
        best = (score, origin, d)
    return None if best is None else xyz(best[1]) + xyz(best[2])


# ---------------------------------------------------------------------------------------------------------------------
# Functions of the kernel
# ---------------------------------------------------------------------------------------------------------------------

def new_model():
    return register(Model())


# ---------------------------------------------------------------------------------------------------------------------
# Parameters bound by sensitivity
# ---------------------------------------------------------------------------------------------------------------------

# Coefficient under which a number does not move with a parameter
SENSITIVITY = 1e-6
# Denominators of the coefficients written as fractions: Params.width / 2
DENOMINATORS = (1, 2, 3, 4, 5, 6, 8, 10, 12, 16, 20, 25, 32, 50, 64, 100)


class Sensitivity:
    """The runs of a script by FreeCadScript, which binds the numbers of the FCStd files it saves to the parameters
    they move with: 'record' runs it as usual, 'probe' with a parameter moved by delta, checking, exporting and saving
    nothing, then 'final' saves the FCStd files again, each number moving with parameters bound to an affine
    expression of them. The runs make the same features in the same order: the numbers of the files match by
    position."""

    def __init__(self):
        self.mode = None
        self.name = None
        self.delta = 0.0
        # numbers of the bindings of each FCStd file saved by the current run
        self.values = []
        # parameter -> (delta, values of its probe)
        self.probes = {}
        # parameters whose probe failed
        self.failed = []
        self.first_handle = 0

    def expressions(self, k, values):
        """The expressions of the numbers of the k-th FCStd file saved, values: None for those that move with no
        parameter. A parameter whose probe failed or made other features binds the numbers equal to it."""
        moved = {}
        by_value = list(self.failed)
        for name, (delta, runs) in self.probes.items():
            if k < len(runs) and len(runs[k]) == len(values):
                moved[name] = (delta, runs[k])
            else:
                by_value.append(name)
        found = []
        for i, v in enumerate(values):
            coefficients = [(name, (probe[i] - v) / delta) for name, (delta, probe) in moved.items()]
            coefficients = [(name, c) for name, c in coefficients if abs(c) > SENSITIVITY]
            if coefficients:
                found.append(affine_expression(v, coefficients))
            else:
                found.append(param_expression(v, by_value) if by_value else None)
        return found


sensitivity = None


def simple_fraction(x):
    """(n, d) when x > 0 is close to n / d, d one of DENOMINATORS, else None"""
    for d in DENOMINATORS:
        n = round(x * d)
        if n > 0 and abs(x * d - n) < SENSITIVITY * d:
            return n, d
    return None


def number(x):
    return '%.12g' % x


def affine_expression(value, coefficients):
    """value as an expression of the parameters: the sum of coefficient * parameter, (name, coefficient) in
    coefficients, plus a constant"""
    terms = []
    constant = value
    for name, c in coefficients:
        ref = 'Params.' + alias(name)
        f = simple_fraction(abs(c))
        if f is None:
            text = '%s * %s' % (number(abs(c)), ref)
        else:
            n, d = f
            c = math.copysign(n / d, c)
            text = ref if n == 1 else '%d * %s' % (n, ref)
            if d != 1:
                text += ' / %d' % d
        constant -= c * params[name]
        terms.append((c < 0, text))
    expression = ('-' if terms[0][0] else '') + terms[0][1]
    for negative, text in terms[1:]:
        expression += (' - ' if negative else ' + ') + text
    if abs(constant) > 1e-9 * max(1.0, abs(value)):
        expression += (' - ' if constant < 0 else ' + ') + number(abs(constant))
    return expression


def is_fcstd(file_name):
    return file_name is not None and os.path.splitext(file_name)[1].lower() == '.fcstd'


def skipped(file_name, bindings):
    """Whether display skips file_name in a run of FreeCadScript: a probe checks and saves nothing, it records the
    numbers of the FCStd files (bindings(), see expressions); the final run saves only the FCStd files, the record run
    did the rest"""
    s = sensitivity
    if s is None or s.mode not in ('probe', 'final'):
        return False
    if s.mode == 'probe':
        if is_fcstd(file_name):
            s.values.append([b[2] for b in bindings()])
        return True
    return not is_fcstd(file_name)


def begin_run(mode, name=None, delta=0.0):
    """Start a run of FreeCadScript: 'record', 'probe' (the parameter name moved by delta) or 'final'"""
    global sensitivity
    if sensitivity is None:
        sensitivity = Sensitivity()
    s = sensitivity
    s.mode, s.name, s.delta, s.values = mode, name, delta, []
    s.first_handle = _last_handle[0]


def end_run(ok):
    """End the run started by begin_run, ok when the script did not fail, and close its models and assemblies
    :return: The number of FCStd files it saved"""
    s = sensitivity
    if s.mode == 'probe':
        if ok:
            s.probes[s.name] = (s.delta, s.values)
        else:
            s.failed.append(s.name)
    count = len(s.values)
    s.mode = None
    opened = [h for h in handles if h > s.first_handle]
    # the assemblies before the models they link to
    for h in sorted(opened, key=lambda h: not isinstance(handles[h], Assembly)):
        close(h)
    return count


def clear_runs():
    global sensitivity
    sensitivity = None


def new_assembly(name):
    return register(Assembly(name))


def start_point(curve):
    return list(construction(curve).start)


def end_point(curve):
    return list(construction(curve).to)


def intersections(c1, c2):
    return [[p.x, p.y] for p in closed_geom(construction(c1)).intersectCC(closed_geom(construction(c2)))]


def volume(path):
    """Volume of the solids of a STEP or BREP file"""
    return Part.read(path).Volume


def set_params(values):
    params.clear()
    params.update(values)


def load_module(name, source):
    """Load Python code sent by the JVM as module name, e.g. the STEP converter"""
    spec = importlib.util.spec_from_loader(name, loader=None)
    module = importlib.util.module_from_spec(spec)
    exec(compile(source, name + '.py', 'exec'), module.__dict__)
    sys.modules[name] = module


def close(handle):
    o = handles.pop(handle, None)
    if o is not None and getattr(o, 'doc', None) is not None and not isinstance(o, PartNode):
        App.closeDocument(o.doc.Name)


FUNCTIONS = {
    'newModel': new_model,
    'newAssembly': new_assembly,
    'startPoint': start_point,
    'endPoint': end_point,
    'intersections': intersections,
    'setParams': set_params,
    'volume': volume,
    'loadModule': load_module,
    'close': close,
    'beginRun': begin_run,
    'endRun': end_run,
    'clearRuns': clear_runs,
}
