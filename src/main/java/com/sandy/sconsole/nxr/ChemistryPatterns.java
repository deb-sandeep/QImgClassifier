package com.sandy.sconsole.nxr;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Chemistry patterns, as the trainer ({@code train.py}:
 * {@code chem_pattern}, {@code chem_decide}) has them: the boost of N for a
 * stem with a measured value, and the patterns that label a Chemistry
 * question the model leaves below its threshold. They read the parsed
 * question's plain stem and options. Their regexes are the model file's
 * {@code chemistryPatterns}, and {@link #check} proves the two agree with
 * the model file's {@code chemistryPatternGolden}.
 */
final class ChemistryPatterns {

    static final String NUMERIC_OPTIONS_N = "chemNumericOptionsN" ;
    static final String OPTION_SETS_X     = "chemOptionSetsX" ;
    static final String COMPARE_X         = "chemCompareX" ;
    static final String CHAIN_X           = "chemChainX" ;
    static final String SCENARIO_X        = "chemScenarioX" ;

    private static final List<String> KEYS = List.of(
            "countStem", "measuredOption", "compareStem", "arrow",
            "asksProduct", "setOption", "scenarioStem" ) ;

    private final Preprocessor        pre ;
    private final Map<String,Pattern> re = new HashMap<>() ;

    /** Multiplies the odds of N for a stem with a measured value. */
    private final double numericStemOdds ;

    /** A scenario stem is X when p(N) and p(R) are both below this. */
    private final double scenarioMax ;

    ChemistryPatterns( JsonNode model, Preprocessor pre ) throws NXRException {

        this.pre             = pre ;
        this.numericStemOdds = ModelFile.number( model,
                                                 "chemistryNumericStemOdds" ) ;
        this.scenarioMax     = ModelFile.number( model,
                                                 "chemistryScenarioMax" ) ;

        JsonNode node = ModelFile.node( model, "chemistryPatterns" ) ;
        for( String key : KEYS ) {
            re.put( key, Preprocessor.pattern( node, key, 0 ) ) ;
        }
    }

    /**
     * Run each golden case (a transcription; the pattern the trainer found,
     * or null; whether its stem is numeric and a scenario; whether it asks
     * for a comparison) and fail on the first that differs.
     */
    void check( JsonNode golden ) throws NXRException {

        if( !golden.isArray() || golden.isEmpty() ) {
            throw new NXRException( "The model file has no Chemistry " +
                                    "pattern golden cases" ) ;
        }
        for( int i = 0 ; i < golden.size() ; i++ ) {
            JsonNode g    = golden.get( i ) ;
            JsonNode want = g.get( "rule" ) ;
            Parsed   q    = pre.parse( ModelFile.text( g, "content" ) ) ;
            String[] got  = match( q ) ;
            String   w    = want == null || want.isNull() ? null
                                                          : want.asText() ;
            String   r    = got == null ? null : got[1] ;

            if( w == null ? r != null : !w.equals( r ) ) {
                throw new NXRException( "Chemistry pattern golden case " +
                                        i + " gives " + r + ", the " +
                                        "trainer " + w ) ;
            }
            if( find( "measuredOption", q.stem() ) !=
                ModelFile.node( g, "numericStem" ).asBoolean()
                || find( "scenarioStem", q.stem() ) !=
                   ModelFile.node( g, "scenarioStem" ).asBoolean()
                || compare( q ) != ModelFile.node( g, "compare" )
                                            .asBoolean() ) {
                throw new NXRException( "Chemistry pattern golden case " +
                                        i + " reads its stem otherwise " +
                                        "than the trainer" ) ;
            }
        }
    }

    /** The first pattern {@code q} matches, as {label, rule}; null if none. */
    String[] match( Parsed q ) {

        List<String> opts = q.options() ;
        String       stem = q.stem() ;
        int          n    = opts.size() ;
        int          num  = 0 ;
        int          meas = 0 ;
        int          sets = 0 ;

        for( String o : opts ) {
            if( pre.numeric( o ) ) {
                num++ ;
                if( find( "measuredOption", o ) ) meas++ ;
            }
            if( find( "setOption", o ) ) sets++ ;
        }

        if( n >= 3 && 4 * num >= 3 * n && !find( "countStem", stem )
            && 2 * meas >= n ) {
            return new String[] { "N", NUMERIC_OPTIONS_N } ;
        }
        if( sets >= 2 ) {
            return new String[] { "X", OPTION_SETS_X } ;
        }
        if( compare( q ) ) {
            return new String[] { "X", COMPARE_X } ;
        }
        if( n >= 3 && 4 * num <= n && count( "arrow", stem ) >= 2
            && find( "asksProduct", stem ) ) {
            return new String[] { "X", CHAIN_X } ;
        }
        return null ;
    }

    /**
     * True if {@code q} asks for a comparison: three or more options, at
     * most a quarter of them numeric, and a comparing stem. Such a question
     * is X even when the model is sure of R.
     */
    boolean compare( Parsed q ) {

        List<String> opts = q.options() ;
        long         num  = opts.stream().filter( pre::numeric ).count() ;

        return opts.size() >= 3 && 4 * num <= opts.size()
               && find( "compareStem", q.stem() ) ;
    }

    /**
     * Boost N in the probabilities {@code p} of {@code q} if its stem shows
     * a measured value: the odds of N, at index {@code n}, are multiplied
     * by {@code chemistryNumericStemOdds} and {@code p} renormalised.
     */
    void boost( Parsed q, double[] p, int n ) {

        if( !find( "measuredOption", q.stem() ) ) return ;

        double sum = 0 ;
        p[n] *= numericStemOdds ;
        for( double v : p ) sum += v ;
        for( int c = 0 ; c < p.length ; c++ ) p[c] /= sum ;
    }

    /**
     * True if {@code q} is a scenario the model doesn't see as numeric or
     * recall: its stem sets up a situation, and {@code pN} and {@code pR}
     * are both below {@code chemistryScenarioMax}.
     */
    boolean scenario( Parsed q, double pN, double pR ) {
        return pN < scenarioMax && pR < scenarioMax
               && find( "scenarioStem", q.stem() ) ;
    }

    private boolean find( String key, String text ) {
        return re.get( key ).matcher( text ).find() ;
    }

    private int count( String key, String text ) {

        int     n = 0 ;
        Matcher m = re.get( key ).matcher( text ) ;

        while( m.find() ) n++ ;
        return n ;
    }
}
