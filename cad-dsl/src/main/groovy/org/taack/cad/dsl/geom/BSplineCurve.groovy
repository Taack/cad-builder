package org.taack.cad.dsl.geom

import groovy.transform.CompileStatic

/**
 * A B-spline curve, as STEP's B_SPLINE_CURVE_WITH_KNOTS and OCCT's Geom_BSplineCurve: its degree, its poles, the
 * multiplicities of its distinct knots and those knots, and the weights of its poles when it is rational.
 */
@CompileStatic
final class BSplineCurve {
    final int degree
    final List<Vec> poles
    final List<Integer> multiplicities
    final List<Double> knots
    /** null when the curve is not rational */
    final List<Double> weights

    BSplineCurve(int degree, List<Vec> poles, List<Integer> multiplicities, List<? extends Number> knots,
                 List<? extends Number> weights = null) {
        if (multiplicities.size() != knots.size()) throw new IllegalArgumentException("${knots.size()} knots, ${multiplicities.size()} multiplicities")
        if (weights != null && weights.size() != poles.size()) throw new IllegalArgumentException("${poles.size()} poles, ${weights.size()} weights")
        this.degree = degree
        this.poles = List.copyOf(poles)
        this.multiplicities = List.copyOf(multiplicities)
        this.knots = knots.collect { Number k -> k.toDouble() }
        this.weights = weights?.collect { Number w -> w.toDouble() }
    }
}
