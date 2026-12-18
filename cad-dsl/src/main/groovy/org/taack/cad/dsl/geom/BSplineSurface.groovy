package org.taack.cad.dsl.geom

import groovy.transform.CompileStatic

/**
 * A B-spline surface, as STEP's B_SPLINE_SURFACE_WITH_KNOTS and OCCT's Geom_BSplineSurface: its degrees along u and v,
 * its poles by rows along u (poles[i][j] at the i-th u, the j-th v), the multiplicities of its distinct knots and those
 * knots along u and v, and the weights of its poles, the same way, when it is rational.
 */
@CompileStatic
final class BSplineSurface {
    final int uDegree
    final int vDegree
    final List<List<Vec>> poles
    final List<Integer> uMultiplicities
    final List<Integer> vMultiplicities
    final List<Double> uKnots
    final List<Double> vKnots
    /** null when the surface is not rational */
    final List<List<Double>> weights

    BSplineSurface(int uDegree, int vDegree, List<List<Vec>> poles, List<Integer> uMultiplicities,
                   List<Integer> vMultiplicities, List<? extends Number> uKnots, List<? extends Number> vKnots,
                   List<List<? extends Number>> weights = null) {
        if (poles.any { List<Vec> row -> row.size() != poles[0].size() }) throw new IllegalArgumentException('Rows of poles of different sizes')
        if (uMultiplicities.size() != uKnots.size() || vMultiplicities.size() != vKnots.size()) {
            throw new IllegalArgumentException('As many multiplicities as knots')
        }
        if (weights != null && (weights.size() != poles.size() || weights.any { List<? extends Number> row -> row.size() != poles[0].size() })) {
            throw new IllegalArgumentException('A weight per pole')
        }
        this.uDegree = uDegree
        this.vDegree = vDegree
        this.poles = poles.collect { List<Vec> row -> List.copyOf(row) }
        this.uMultiplicities = List.copyOf(uMultiplicities)
        this.vMultiplicities = List.copyOf(vMultiplicities)
        this.uKnots = uKnots.collect { Number k -> k.toDouble() }
        this.vKnots = vKnots.collect { Number k -> k.toDouble() }
        this.weights = weights?.collect { List<? extends Number> row -> row.collect { Number w -> w.toDouble() } }
    }
}
