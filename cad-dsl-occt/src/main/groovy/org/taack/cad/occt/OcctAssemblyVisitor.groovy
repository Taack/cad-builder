package org.taack.cad.occt

import groovy.transform.CompileStatic
import org.taack.cad.dsl.CadDisplay
import org.taack.cad.dsl.CadImages
import org.taack.cad.dsl.Color
import org.taack.cad.dsl.DisplayOption
import org.taack.cad.dsl.ICadDslAssemblyVisitor
import org.taack.cad.dsl.ICadDslNode
import org.taack.cad.dsl.ICadDslVisitor
import org.taack.cad.dsl.kernel.CadKernels
import org.taack.cad.dsl.geom.Frame
import org.taack.cad.dsl.geom.Trsf
import org.taack.cad.dsl.geom.Vec

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

import static org.taack.occt.NativeLib.*
import org.taack.occt.NativeLib
import static org.taack.cad.occt.Natives.lastError
import static org.taack.cad.occt.Natives.own

/**
 * Assembly tree of native CadNodes: parts made of the solids built by {@link CadDslVisitor}s, and assemblies
 * of placed nodes. A node placed several times is shared.
 */
@CompileStatic
class OcctAssemblyVisitor implements ICadDslAssemblyVisitor {
    // Owns the native objects of this assembly (see Natives); the nodes copy the shapes and share their components
    private final Arena nativeScope = Natives.openScope()

    final MemorySegment node
    private int frameCount = 0
    private double fps = 0

    OcctAssemblyVisitor(String name) {
        try (Arena arena = Arena.ofConfined()) {
            node = own(handle_CadNode__assembly__name(cString(arena, name)), NativeLib::delete_handle_CadNode)
        }
    }

    @Override
    ICadDslNode visitPart(String name, Color color, ICadDslVisitor solid) {
        MemorySegment shape = ((CadDslVisitor) CadKernels.unwrap(solid)).resultShape()
        if (!shape) throw new IllegalArgumentException("Empty part ${name ?: ''}: build a solid before adding it to the assembly")
        CadDslVisitor.Tr.cur "assembly part: $name, $shape, color: $color"
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment n = color ?
                    handle_CadNode__part__TopoDS_Shape_name_hasColor_r_g_b_a(shape, cString(arena, name), 1, color.r, color.g, color.b, color.a) :
                    handle_CadNode__part__TopoDS_Shape_name_hasColor_r_g_b_a(shape, cString(arena, name), 0, 0d, 0d, 0d, 1d)
            n = own(n, NativeLib::delete_handle_CadNode)
            ((CadDslVisitor) CadKernels.unwrap(solid)).applyFaceColors(n)
            new OcctPart(n, shape)
        }
    }

    @Override
    ICadDslNode visitImportStep(String fileName, String name) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment n = handle_CadNode__STEPCAFControl_Reader__fileName_name(arena.allocateFrom(fileName), cString(arena, name))
            if (n == MemorySegment.NULL) throw new IllegalArgumentException("importStep($fileName): ${lastError()}")
            n = own(n, NativeLib::delete_handle_CadNode)
            CadDslVisitor.Tr.cur "assembly importStep: $fileName, $name"
            // the shapes in one compound, for the face queries
            new OcctPart(n, own(new_TopoDS_Shape__CadNode__compound(n), NativeLib::delete_TopoDS_Shape))
        }
    }

    @Override
    void visitPlace(ICadDslNode node, Trsf location) {
        MemorySegment n = node instanceof OcctAssemblyVisitor ? ((OcctAssemblyVisitor) node).node : ((OcctPart) node).node
        _CadNode__AddComponent__node_location(this.node, n, gpTrsf(location))
    }

    @Override
    void visitMove(int component, Trsf location, List<Trsf> frames) {
        _CadNode__SetLocation__index_location(node, component, gpTrsf(location))
        try (Arena arena = Arena.ofConfined()) {
            double[] values = new double[12 * (frames ? frames.size() : 0)]
            frames?.eachWithIndex { Trsf f, int i -> System.arraycopy(f.values(), 0, values, 12 * i, 12) }
            _CadNode__SetFrames__index_count_values(node, component, frames ? frames.size() : 0, arena.allocateFrom(ValueLayout.JAVA_DOUBLE, values))
        }
    }

    @Override
    void visitAnimation(int frameCount, double fps) {
        this.frameCount = frameCount
        this.fps = fps
    }

    private static MemorySegment gpTrsf(Trsf location) {
        double[] v = location.values()
        MemorySegment trsf = own(new_gp_Trsf(), NativeLib::delete_gp_Trsf)
        _gp_Trsf__SetValues(trsf, v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7], v[8], v[9], v[10], v[11])
        trsf
    }

    @Override
    Frame visitFaceFrame(ICadDslNode part, Vec direction, Vec position) {
        Vec p = position ?: new Vec()
        double[] f = Natives.doubles(R6_TopoDS_Shape__PlanarFace__dir_hasPos_pos(((OcctPart) part).shape,
                direction.x, direction.y, direction.z, position ? 1 : 0, p.x, p.y, p.z), 6)
        f ? new Frame(new Vec(f[0], f[1], f[2]), new Vec(f[3], f[4], f[5])) : null
    }

    @Override
    Frame visitAxisFrame(ICadDslNode part, Vec position) {
        Vec p = position ?: new Vec()
        double[] f = Natives.doubles(R6_TopoDS_Shape__CylindricalFaceAxis__hasPos_pos(((OcctPart) part).shape,
                position ? 1 : 0, p.x, p.y, p.z), 6)
        f ? new Frame(new Vec(f[0], f[1], f[2]), new Vec(f[3], f[4], f[5])) : null
    }

    @Override
    void display(String fileName, DisplayOption option) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment o = OcctDisplayOptions.of(arena, option)
            if (fileName?.contains('%')) {
                // an image per frame
                int count = Math.max(frameCount, 1)
                List<File> files = (0..<count).collect { int i -> new File(String.format(fileName, i)) }
                files*.parentFile.findAll { it != null }.unique()*.mkdirs()
                OcctDisplayOptions.check(option, fileName)
                dumpAssemblyFrames(node, frameCount ? count : 0, 1920, 1080, arena.allocateFrom(files*.path.join('\n')), o)
                files.each { CadImages.convert(it) }
            } else if (fileName) {
                MemorySegment t = arena.allocateFrom(fileName)
                if (fileName.endsWith(".step")) {
                    write_step_assembly(node, t)
                } else if (fileName.endsWith(".stl")) {
                    write_stl_assembly(node, t)
                } else if (fileName.endsWith(CadDisplay.GLTF_EXTENSION)) {
                    if (!write_glb_assembly(node, frameCount, fps, t)) throw new IllegalStateException("display($fileName): ${lastError()}")
                } else {
                    OcctDisplayOptions.check(option, fileName)
                    dumpAssembly(node, 1920, 1080, t, o)
                    CadImages.convert(new File(fileName))
                }
            } else if (frameCount > 1) visualize_animation(node, frameCount, fps, o)
            else visualize_assembly(node, o)
        }
    }

    private static MemorySegment cString(Arena arena, String s) {
        s == null ? MemorySegment.NULL : arena.allocateFrom(s)
    }
}
