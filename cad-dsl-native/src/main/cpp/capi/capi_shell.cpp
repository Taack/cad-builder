// A solid given by its faces, as a STEP file gives them: see new_TopoDS_Shape__BRepBuilderAPI_Sewing__faces

#include "capi_internal.hxx"

#include <BRepAdaptor_Curve.hxx>
#include <BRepBuilderAPI_MakeEdge.hxx>
#include <TopExp.hxx>
#include <BRepBuilderAPI_MakeFace.hxx>
#include <BRepBuilderAPI_MakeSolid.hxx>
#include <BRepBuilderAPI_MakeVertex.hxx>
#include <BRep_Tool.hxx>
#include <Geom_Line.hxx>
#include <TopoDS_Vertex.hxx>
#include <BRepBuilderAPI_MakeWire.hxx>
#include <BRepBuilderAPI_Sewing.hxx>
#include <BRepGProp.hxx>
#include <BRep_Builder.hxx>
#include <GProp_GProps.hxx>
#include <GeomAPI_ProjectPointOnCurve.hxx>
#include <Geom_BSplineCurve.hxx>
#include <Geom_BSplineSurface.hxx>
#include <Geom_Circle.hxx>
#include <Geom_ConicalSurface.hxx>
#include <Geom_CylindricalSurface.hxx>
#include <Geom_Ellipse.hxx>
#include <Geom_Plane.hxx>
#include <Geom_SphericalSurface.hxx>
#include <Geom_ToroidalSurface.hxx>
#include <ShapeFix_Face.hxx>
#include <TColStd_Array1OfInteger.hxx>
#include <TColStd_Array1OfReal.hxx>
#include <TColStd_Array2OfReal.hxx>
#include <TColgp_Array1OfPnt.hxx>
#include <TColgp_Array2OfPnt.hxx>
#include <TopExp_Explorer.hxx>
#include <TopoDS.hxx>
#include <TopoDS_Shell.hxx>
#include <gp_Ax2.hxx>
#include <gp_Ax3.hxx>

#include <cmath>
#include <algorithm>
#include <string>
#include <vector>

namespace {

// Reads the data in order; each value is read in its own statement, the order of the arguments of a call being free
class Reader {
public:
    Reader(const double *data, int size) : data(data), size(size) {}

    double next() {
        if (at >= size) throw Standard_Failure("shell: the data ends too soon");
        return data[at++];
    }

    int count() {
        double v = next();
        if (v < 0 || v != std::floor(v)) throw Standard_Failure(("shell: not a count at " + std::to_string(at - 1)).c_str());
        return static_cast<int>(v);
    }

    gp_Pnt point() {
        double x = next();
        double y = next();
        double z = next();
        return gp_Pnt(x, y, z);
    }

    gp_Dir dir() {
        double x = next();
        double y = next();
        double z = next();
        return gp_Dir(x, y, z);
    }

    // origin, z, x
    gp_Ax3 frame() {
        gp_Pnt origin = point();
        gp_Dir z = dir();
        gp_Dir x = dir();
        return gp_Ax3(origin, z, x);
    }

    bool done() const { return at == size; }

private:
    const double *data;
    int size;
    int at = 0;
};

void knots(Reader &in, TColStd_Array1OfInteger &mults, TColStd_Array1OfReal &values, int n) {
    for (int i = 1; i <= n; i++) mults.SetValue(i, in.count());
    for (int i = 1; i <= n; i++) values.SetValue(i, in.next());
}

occ::handle<Geom_Surface> surface(Reader &in) {
    int kind = in.count();
    switch (kind) {
        case 1: return new Geom_Plane(in.frame());
        case 2: {
            gp_Ax3 frame = in.frame();
            double radius = in.next();
            double angle = in.next();
            if (std::abs(angle) < 1e-12) return new Geom_CylindricalSurface(frame, radius);
            return new Geom_ConicalSurface(frame, angle, radius);
        }
        case 3: {
            gp_Ax3 frame = in.frame();
            double radius = in.next();
            return new Geom_SphericalSurface(frame, radius);
        }
        case 4: {
            gp_Ax3 frame = in.frame();
            double major = in.next();
            double minor = in.next();
            return new Geom_ToroidalSurface(frame, major, minor);
        }
        case 5: {
            int uDegree = in.count();
            int vDegree = in.count();
            int nu = in.count();
            int nv = in.count();
            bool rational = in.count() != 0;
            TColgp_Array2OfPnt poles(1, nu, 1, nv);
            for (int i = 1; i <= nu; i++)
                for (int j = 1; j <= nv; j++) poles.SetValue(i, j, in.point());
            TColStd_Array2OfReal weights(1, nu, 1, nv);
            for (int i = 1; i <= nu; i++)
                for (int j = 1; j <= nv; j++) weights.SetValue(i, j, rational ? in.next() : 1.0);
            int nuk = in.count();
            TColStd_Array1OfInteger uMults(1, nuk);
            TColStd_Array1OfReal uKnots(1, nuk);
            knots(in, uMults, uKnots, nuk);
            int nvk = in.count();
            TColStd_Array1OfInteger vMults(1, nvk);
            TColStd_Array1OfReal vKnots(1, nvk);
            knots(in, vMults, vKnots, nvk);
            if (rational) return new Geom_BSplineSurface(poles, weights, uKnots, vKnots, uMults, vMults, uDegree, vDegree);
            return new Geom_BSplineSurface(poles, uKnots, vKnots, uMults, vMults, uDegree, vDegree);
        }
        default: throw Standard_Failure(("shell: unknown surface " + std::to_string(kind)).c_str());
    }
}

// The curve of an edge, null for a line
occ::handle<Geom_Curve> curve(Reader &in) {
    int kind = in.count();
    switch (kind) {
        case 1: return nullptr;
        case 2: {
            gp_Ax3 frame = in.frame();
            double r1 = in.next();
            double r2 = in.next();
            gp_Ax2 axes = frame.Ax2();
            if (std::abs(r1 - r2) < 1e-12) return new Geom_Circle(axes, r1);
            // OCCT wants the major radius along x
            if (r1 < r2) {
                axes.SetXDirection(axes.YDirection());
                std::swap(r1, r2);
            }
            return new Geom_Ellipse(axes, r1, r2);
        }
        case 3: {
            int degree = in.count();
            int n = in.count();
            bool rational = in.count() != 0;
            TColgp_Array1OfPnt poles(1, n);
            for (int i = 1; i <= n; i++) poles.SetValue(i, in.point());
            TColStd_Array1OfReal weights(1, n);
            for (int i = 1; i <= n; i++) weights.SetValue(i, rational ? in.next() : 1.0);
            int nk = in.count();
            TColStd_Array1OfInteger mults(1, nk);
            TColStd_Array1OfReal values(1, nk);
            knots(in, mults, values, nk);
            if (rational) return new Geom_BSplineCurve(poles, weights, values, mults, degree);
            return new Geom_BSplineCurve(poles, values, mults, degree);
        }
        default: throw Standard_Failure(("shell: unknown curve " + std::to_string(kind)).c_str());
    }
}

// The parameter of the point on the curve
double parameter(const occ::handle<Geom_Curve> &c, const gp_Pnt &p, double tolerance) {
    GeomAPI_ProjectPointOnCurve projection(p, c);
    if (projection.NbPoints() == 0 || projection.LowerDistance() > tolerance) {
        std::string at = std::to_string(p.X()) + ", " + std::to_string(p.Y()) + ", " + std::to_string(p.Z());
        std::string off = projection.NbPoints() == 0 ? "" : " by " + std::to_string(projection.LowerDistance());
        throw Standard_Failure(("shell: an edge does not end on its curve, at (" + at + ")" + off).c_str());
    }
    return projection.LowerDistanceParameter();
}

// The edge of the curve between the vertices of a loop, shared by the edges next to it: the vertices widened to the
// curve when the points written are off it (by the rounding, or by the tolerance of the file); gap the widest
TopoDS_Edge edge(occ::handle<Geom_Curve> c, const TopoDS_Vertex &from, const TopoDS_Vertex &to, bool reversed,
                 double tolerance, double &gap) {
    // the curve goes from a to b
    TopoDS_Vertex a = reversed ? to : from;
    TopoDS_Vertex b = reversed ? from : to;
    gp_Pnt pa = BRep_Tool::Pnt(a);
    gp_Pnt pb = BRep_Tool::Pnt(b);
    double ua, ub;
    if (c.IsNull()) {
        if (pa.Distance(pb) < Precision::Confusion()) throw Standard_Failure("shell: a line of no length");
        c = new Geom_Line(pa, gp_Dir(gp_Vec(pa, pb)));
        ua = 0;
        ub = pa.Distance(pb);
    } else if (a.IsSame(b)) {
        // a closed edge, a whole circle
        if (!c->IsClosed()) throw Standard_Failure("shell: an edge from a point back to it on an open curve");
        ua = parameter(c, pa, tolerance);
        ub = c->IsPeriodic() ? ua + c->Period() : c->LastParameter();
        if (!c->IsPeriodic()) ua = c->FirstParameter();
    } else {
        ua = parameter(c, pa, tolerance);
        ub = parameter(c, pb, tolerance);
        if (c->IsPeriodic()) {
            while (ub <= ua + Precision::PConfusion()) ub += c->Period();
        } else if (c->IsClosed() && ub <= ua + Precision::PConfusion()) {
            // a closed curve, as an intersection: its first and last parameters are at the same point
            double first = c->FirstParameter(), last = c->LastParameter(), close = (last - first) * 1e-9;
            if (std::abs(ua - last) <= close) ua = first;
            else if (std::abs(ub - first) <= close) ub = last;
        }
    }
    BRep_Builder builder;
    TopoDS_Edge e;
    builder.MakeEdge(e, c, Precision::Confusion());
    builder.Add(e, a.Oriented(TopAbs_FORWARD));
    builder.Add(e, b.Oriented(TopAbs_REVERSED));
    builder.Range(e, ua, ub);
    double ga = c->Value(ua).Distance(pa), gb = c->Value(ub).Distance(pb);
    // a closed edge has the same vertex at both ends: its orientation tells which end
    builder.UpdateVertex(TopoDS::Vertex(a.Oriented(TopAbs_FORWARD)), ua, e, std::max(ga * 1.01, Precision::Confusion()));
    builder.UpdateVertex(TopoDS::Vertex(b.Oriented(TopAbs_REVERSED)), ub, e, std::max(gb * 1.01, Precision::Confusion()));
    gap = std::max(gap, std::max(ga, gb));
    if (reversed) e.Reverse();
    return e;
}

// The edge of the face going the other way from the end of e to its start, through its middle
TopoDS_Edge same(const std::vector<TopoDS_Edge> &edges, const TopoDS_Edge &e, double tolerance) {
    TopoDS_Vertex start = TopExp::FirstVertex(e, true), end = TopExp::LastVertex(e, true);
    BRepAdaptor_Curve curve(e);
    gp_Pnt middle = curve.Value((curve.FirstParameter() + curve.LastParameter()) / 2);
    for (const TopoDS_Edge &other : edges) {
        if (!TopExp::FirstVertex(other, true).IsSame(end) || !TopExp::LastVertex(other, true).IsSame(start)) continue;
        BRepAdaptor_Curve c(other);
        if (c.Value((c.FirstParameter() + c.LastParameter()) / 2).Distance(middle) < tolerance) return other;
    }
    return TopoDS_Edge();
}

TopoDS_Face face(Reader &in, double tolerance, double &gap) {
    occ::handle<Geom_Surface> s = surface(in);
    bool sameSense = in.count() != 0;
    int loops = in.count();
    // without loop, the face is the whole surface: a sphere
    BRepBuilderAPI_MakeFace make;
    make.Init(s, loops == 0, Precision::Confusion());
    BRep_Builder builder;
    // a point written several times is one vertex, as in the STEP file
    std::vector<TopoDS_Vertex> vertices;
    std::vector<TopoDS_Edge> built;
    auto vertex = [&](const gp_Pnt &p) {
        for (const TopoDS_Vertex &v : vertices)
            if (BRep_Tool::Pnt(v).Distance(p) < Precision::Confusion()) return v;
        TopoDS_Vertex v = BRepBuilderAPI_MakeVertex(p);
        vertices.push_back(v);
        return v;
    };
    for (int l = 0; l < loops; l++) {
        TopoDS_Vertex at = vertex(in.point());
        int edges = in.count();
        TopoDS_Wire wire;
        builder.MakeWire(wire);
        for (int i = 0; i < edges; i++) {
            occ::handle<Geom_Curve> c = curve(in);
            TopoDS_Vertex to = vertex(in.point());
            bool reversed = in.count() != 0;
            TopoDS_Edge e = edge(c, at, to, reversed, tolerance, gap);
            // an edge back along one of the face, its seam: the same edge used twice, as in the STEP file
            TopoDS_Edge seam = same(built, e, tolerance);
            if (!seam.IsNull()) e = TopoDS::Edge(seam.Reversed());
            else built.push_back(e);
            builder.Add(wire, e);
            at = to;
        }
        wire.Closed(true);
        // STEP draws the loops counterclockwise around the outward normal, OCCT around the normal of the surface
        if (!sameSense) wire.Reverse();
        make.Add(wire);
    }
    if (!make.IsDone()) throw Standard_Failure("shell: cannot make a face");
    // the edges have no curve on the surface until ShapeFix_Face projects them
    ShapeFix_Face fix(make.Face());
    fix.SetPrecision(Precision::Confusion());
    fix.SetMaxTolerance(tolerance);
    // the loops are oriented as they are written: FixOrientation reverses some loops on a torus
    fix.FixOrientationMode() = 0;
    fix.Perform();
    TopoDS_Face f = fix.Face();
    if (!sameSense) f.Reverse();
    return f;
}

} // namespace

extern "C" TopoDS_Shape *new_TopoDS_Shape__BRepBuilderAPI_Sewing__faces(const double *data, int size, double tolerance) {
    TRACE("");
    return guard(__func__, [&] {
        Reader in(data, size);
        int faces = in.count();
        // the faces apart, then sewn with the widest gap between a vertex and its curves
        std::vector<TopoDS_Face> sides;
        double gap = 0;
        for (int i = 0; i < faces; i++) sides.push_back(face(in, tolerance, gap));
        BRepBuilderAPI_Sewing sewing(std::max(Precision::Confusion() * 10, gap * 2));
        for (const TopoDS_Face &f : sides) sewing.Add(f);
        if (!in.done()) throw Standard_Failure("shell: data left after the faces");
        sewing.Perform();
        TopoDS_Shape sewn = sewing.SewedShape();
        BRepBuilderAPI_MakeSolid solid;
        int shells = 0;
        for (TopExp_Explorer shell(sewn, TopAbs_SHELL); shell.More(); shell.Next(), shells++) solid.Add(TopoDS::Shell(shell.Current()));
        if (shells == 0) {
            // a single face, a whole sphere
            TopoDS_Shell shell;
            BRep_Builder builder;
            builder.MakeShell(shell);
            for (TopExp_Explorer f(sewn, TopAbs_FACE); f.More(); f.Next()) builder.Add(shell, f.Current());
            solid.Add(shell);
        }
        if (!solid.IsDone()) throw Standard_Failure("shell: cannot make a solid of the faces");
        // the faces keep their orientation: the solid is turned inside out when its normals point inward (ShapeFix_Solid,
        // which orients the shells, adds matter to some solids)
        TopoDS_Shape made = solid.Solid();
        GProp_GProps volume;
        BRepGProp::VolumeProperties(made, volume);
        if (volume.Mass() < 0) made.Reverse();
        return new TopoDS_Shape(made);
    });
}
