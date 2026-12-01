package com.sandy.sconsole.nxr;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Labels a question N (numeric), X (reasoning) or R (recall) locally, from
 * its transcription (the markdown the server stores) and the metadata the
 * server has, by a pipeline of tiers: rules on the metadata, a Maths gate
 * and a trained model, with Chemistry patterns around it. When it can't
 * label a question with enough confidence it gives a null value, and the
 * AI or a human labels it. Specified in
 * {@code docs/feature-enhancements/2026-10-30/nxr-classifier/feature-design.md};
 * the model file is version 2, read from transcriptions.
 * <p>
 * The text features mirror the trainer ({@code train.py} in the question
 * bank's {@code supporting-artefacts/analysis/nxr-model-v2/}), and
 * {@link #load} proves it with the model file's golden cases.
 * <p>
 * Standalone, like {@code TopicResolver}: the JDK and Jackson only, no
 * Lombok, no SLF4J and no project imports, so it can be copied into another
 * app unchanged. Thread-safe: one instance serves every thread.
 */
public final class NXRClassifier {

    /** The subject codes a question may have. */
    private static final Set<String> SUBJECTS = Set.of( "P", "C", "M" ) ;

    /** Most a golden case's probability may differ from the trainer's. */
    private static final double GOLDEN_TOLERANCE = 1e-6 ;

    private final Rules        rules ;
    private final Preprocessor pre ;
    private final Features     features ;
    private final LinearModel  model ;

    /** The fewest characters of plain text the model reads. */
    private final int minChars ;

    /** Null when the model file switches them off. */
    private final ChemistryPatterns chemistry ;

    private NXRClassifier( Rules rules, Preprocessor pre, Features features,
                           LinearModel model, int minChars,
                           ChemistryPatterns chemistry ) {
        this.rules     = rules ;
        this.pre       = pre ;
        this.features  = features ;
        this.model     = model ;
        this.minChars  = minChars ;
        this.chemistry = chemistry ;
    }

    /**
     * Load the model file and check it against its golden cases.
     *
     * @param modelFile the trained model (JSON, version 2)
     * @throws NXRException if the model file is missing, unreadable, of an
     *         unknown version or input, or inconsistent, or a golden case
     *         parses or scores otherwise than the trainer, or a Chemistry
     *         pattern golden case matches otherwise
     */
    public static NXRClassifier load( Path modelFile ) throws NXRException {

        JsonNode          root     = ModelFile.read( modelFile ) ;
        Preprocessor      pre      = new Preprocessor( root ) ;
        Features          features = new Features( root, pre ) ;
        LinearModel       model    = new LinearModel( root, features.size() ) ;
        Rules             rules    = new Rules( root ) ;
        ChemistryPatterns chem     = rules.chemistryPatterns()
                                     ? new ChemistryPatterns( root, pre )
                                     : null ;
        NXRClassifier     c        = new NXRClassifier(
                rules, pre, features, model,
                (int) ModelFile.number( root, "minChars" ), chem ) ;

        c.checkGolden( ModelFile.node( root, "golden" ) ) ;
        if( chem != null ) {
            if( model.index( "R" ) < 0 ) {
                throw new NXRException( "'classes' has no R" ) ;
            }
            chem.check( ModelFile.node( root, "chemistryPatternGolden" ) ) ;
        }
        return c ;
    }

    /**
     * Parse and score each golden case (a transcription and metadata, with
     * the trainer's parts and probabilities) and fail on the first that
     * drifts.
     */
    private void checkGolden( JsonNode golden ) throws NXRException {

        if( !golden.isArray() || golden.isEmpty() ) {
            throw new NXRException( "The model file has no golden cases" ) ;
        }
        for( int i = 0 ; i < golden.size() ; i++ ) {
            JsonNode g     = golden.get( i ) ;
            JsonNode topic = g.get( "topicId" ) ;
            Parsed   q     = pre.parse( ModelFile.text( g, "content" ) ) ;

            checkParsed( i, q, ModelFile.node( g, "parsed" ) ) ;

            double[] want = ModelFile.doubles( ModelFile.node( g, "p" ),
                                               "golden.p" ) ;
            double[] got  = model.probabilities( features.vector(
                    q, ModelFile.text( g, "subject" ),
                    ModelFile.text( g, "problemType" ),
                    topic == null || topic.isNull() ? null : topic.asInt() ) ) ;

            if( want.length != got.length ) {
                throw new NXRException( "Golden case " + i + " has " +
                                        want.length + " probabilities" ) ;
            }
            for( int c = 0 ; c < got.length ; c++ ) {
                double dp = Math.abs( got[c] - want[c] ) ;
                if( dp > GOLDEN_TOLERANCE ) {
                    throw new NXRException( String.format( Locale.ROOT,
                            "Golden case %d scores %s %.9f, the trainer " +
                            "%.9f: the Java features drift from the " +
                            "trainer's", i, model.label( c ), got[c],
                            want[c] ) ) ;
                }
            }
        }
    }

    /** Fail if golden case {@code i} parses otherwise than the trainer's. */
    private static void checkParsed( int i, Parsed q, JsonNode want )
            throws NXRException {

        List<String> opts = new ArrayList<>() ;
        for( JsonNode o : ModelFile.node( want, "options" ) ) {
            opts.add( o.asText() ) ;
        }
        String field = !q.stem().equals( ModelFile.text( want, "stem" ) )
                       ? "stem"
                     : !q.options().equals( opts ) ? "options"
                     : q.statements() != ModelFile.node( want, "statements" )
                                                  .asInt()
                       ? "statements"
                     : !q.figure().equals( ModelFile.text( want, "figure" ) )
                       ? "figure"
                     : null ;
        if( field != null ) {
            throw new NXRException( "Golden case " + i + " parses its " +
                                    field + " otherwise than the trainer" ) ;
        }
    }

    /**
     * Label one question. Never throws: a fault on the question gives a
     * null value with the reason.
     *
     * @param transcription the question's transcription as the server stores
     *        it (an LCT question's with its passage, which isn't read);
     *        null if it has none
     * @param subject       "P", "C" or "M"
     * @param problemType   SCA, MCA, ART, CMT, LCT, MMT, NVT or IVT
     * @param topicId       the server's topic id; null if unknown
     */
    public NXRResult classify( String transcription, String subject,
                               String problemType, Integer topicId ) {
        try {
            return tiers( transcription, subject, problemType, topicId ) ;
        }
        catch( Exception e ) {
            return none( 0, "failed: " + e, null ) ;
        }
    }

    private NXRResult tiers( String transcription, String subject,
                             String type, Integer topicId )
            throws NXRException {

        if( !SUBJECTS.contains( subject ) ) {
            return none( 0, "unknown subject", null ) ;
        }

        String[] rule = rules.rule( subject, type ) ;
        if( rule != null ) {
            return new NXRResult( rule[0], 1.0, NXRResult.Method.RULE,
                                  rule[1], null, rule[0] ) ;
        }

        if( transcription == null ) return none( 0, "no transcription", null ) ;
        Parsed q    = pre.parse( transcription ) ;
        String text = q.full() ;

        if( text.codePointCount( 0, text.length() ) < minChars ) {
            return none( 0, "text empty", text ) ;
        }
        if( subject.equals( "M" ) && rules.gatePasses( text ) ) {
            return new NXRResult( "N", 1.0, NXRResult.Method.GATE,
                                  Rules.MATHS_GATE, text, "N" ) ;
        }

        double[] p  = model.probabilities(
                features.vector( q, subject, type, topicId ) ) ;
        double   pN = p[model.index( "N" )] ;
        String pmLabel = rules.noRecall( subject, pN ) ;
        if( pmLabel != null ) {
            return new NXRResult( pmLabel, pmLabel.equals( "N" ) ? pN : 1 - pN,
                                  NXRResult.Method.MODEL, Rules.PM_NO_RECALL,
                                  text, pmLabel ) ;
        }

        boolean chem = chemistry != null && subject.equals( "C" ) ;
        if( chem ) chemistry.boost( q, p, model.index( "N" ) ) ;

        int    best      = argmax( p ) ;
        String label     = model.label( best ) ;
        double threshold = model.threshold( subject, type,
                                            features.trained( type ), label ) ;
        if( p[best] < threshold && chem ) {
            String[] cp = chemistry.match( q ) ;
            if( cp != null ) {
                return new NXRResult( cp[0], 1.0, NXRResult.Method.RULE,
                                      cp[1], text, cp[0] ) ;
            }
            if( chemistry.scenario( q, p[model.index( "N" )],
                                    p[model.index( "R" )] ) ) {
                return new NXRResult( "X", 1.0, NXRResult.Method.RULE,
                                      ChemistryPatterns.SCENARIO_X, text,
                                      "X" ) ;
            }
        }
        if( p[best] >= threshold && chem && label.equals( "R" )
            && chemistry.compare( q ) ) {
            // a comparison is reasoning, however sure the model is of recall
            return new NXRResult( "X", 1.0, NXRResult.Method.RULE,
                                  ChemistryPatterns.COMPARE_X, text, "X" ) ;
        }
        if( p[best] < threshold ) {
            return new NXRResult( null, p[best], NXRResult.Method.NONE,
                    String.format( Locale.ROOT, "low confidence %.2f < %.2f",
                                   p[best], threshold ), text, label ) ;
        }
        return new NXRResult( label, p[best], NXRResult.Method.MODEL, null,
                              text, label ) ;
    }

    private static int argmax( double[] p ) {

        int best = 0 ;
        for( int c = 1 ; c < p.length ; c++ ) {
            if( p[c] > p[best] ) best = c ;
        }
        return best ;
    }

    private static NXRResult none( double confidence, String reason,
                                   String text ) {
        return new NXRResult( null, confidence, NXRResult.Method.NONE,
                              reason, text, null ) ;
    }
}
