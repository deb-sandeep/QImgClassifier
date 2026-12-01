package com.sandy.sconsole.nxr;

import com.fasterxml.jackson.databind.JsonNode;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * The text side of the classifier, as the model file's
 * {@code preprocessing} section defines it and the trainer ({@code train.py}
 * of {@code nxr-model-v2}: {@code plain}, {@code parse}, {@code tokens},
 * {@code terms}) does it: a transcription (markdown, LaTeX, {@code \ce{}},
 * {@code >} figure lines) split into stem, options, statements, figure and
 * passage, each as lower-case plain text, and the terms the model reads. The
 * golden cases check that the two agree.
 * <p>
 * The patterns are compiled with Unicode classes, as Python's {@code re}
 * has them for str patterns; whitespace is Python's ({@code str.isspace}),
 * which also counts the separators U+001C-U+001F.
 */
final class Preprocessor {

    private static final Pattern WHITESPACE = Pattern.compile(
            "[\\s\\x1c-\\x1f]+", Pattern.UNICODE_CHARACTER_CLASS ) ;

    /** A marker line's list bullet or table bar, before its label. */
    private static final Pattern MARKER_LEAD = Pattern.compile(
            "^[\\s\\x1c-\\x1f]*(?:[-*+][\\s\\x1c-\\x1f]+|\\|[\\s\\x1c-\\x1f]*)",
            Pattern.UNICODE_CHARACTER_CLASS ) ;

    private static final Pattern NOT_ALNUM = Pattern.compile( "[^A-Za-z0-9]" ) ;

    /** The labels of the roman family; "v" counts as a letter. */
    private static final Set<String> ROMAN = Set.of( "i", "ii", "iii", "iv" ) ;

    /** The labels an option list starts with, per family. */
    private static final Set<String> FIRSTS = Set.of( "d:1", "l:a", "r:i" ) ;

    private final String       questionMarker ;
    private final Pattern      figureLine ;
    private final Pattern      figureStrip ;
    private final Pattern      markerLine ;
    private final Pattern      figureOption ;
    private final Pattern      smilesLine ;
    private final List<String> blankOut = new ArrayList<>() ;
    private final Pattern      layoutCommand ;
    private final Pattern      command ;
    private final Pattern      drop ;
    private final Pattern      token ;
    private final String       numberToken ;
    private final String       figureToken ;
    private final String       optionPrefix ;
    private final int[]        ngrams ;

    Preprocessor( JsonNode model ) throws NXRException {

        JsonNode pre = ModelFile.node( model, "preprocessing" ) ;

        questionMarker = ModelFile.text( pre, "questionMarker" ) ;
        figureLine     = pattern( pre, "figureLinePattern", 0 ) ;
        figureStrip    = pattern( pre, "figureStripPattern",
                                  Pattern.CASE_INSENSITIVE ) ;
        markerLine     = pattern( pre, "markerLinePattern", 0 ) ;
        figureOption   = pattern( pre, "figureOptionPattern",
                                  Pattern.CASE_INSENSITIVE ) ;
        smilesLine     = pattern( pre, "smilesLinePattern",
                                  Pattern.CASE_INSENSITIVE ) ;
        layoutCommand  = pattern( pre, "layoutCommandPattern", 0 ) ;
        command        = pattern( pre, "commandPattern", 0 ) ;
        drop           = pattern( pre, "dropPattern", 0 ) ;
        token          = pattern( pre, "token", 0 ) ;
        numberToken    = ModelFile.text( pre, "numberToken" ) ;
        figureToken    = ModelFile.text( pre, "figureToken" ) ;
        optionPrefix   = ModelFile.text( pre, "optionPrefix" ) ;
        ngrams         = ModelFile.ints( ModelFile.node( model, "tokeniser" ),
                                         "ngrams" ) ;

        for( JsonNode s : ModelFile.node( pre, "blankOut" ) ) {
            blankOut.add( s.asText() ) ;
        }
        for( int n : ngrams ) {
            if( n < 1 ) throw new NXRException( "tokeniser.ngrams: " + n ) ;
        }
    }

    /**
     * The regex at {@code key} of {@code node}, with Unicode classes and
     * {@code flags}.
     */
    static Pattern pattern( JsonNode node, String key, int flags )
            throws NXRException {
        try {
            return Pattern.compile( ModelFile.text( node, key ),
                                    flags | Pattern.UNICODE_CHARACTER_CLASS ) ;
        }
        catch( PatternSyntaxException e ) {
            throw new NXRException( "Bad regex at " + key + ": " +
                                    e.getMessage(), e ) ;
        }
    }

    /** {@code s} without leading and trailing whitespace, as Python's strip. */
    static String strip( String s ) {

        int from = 0 ;
        int to   = s.length() ;

        while( from < to && isSpace( s.charAt( from ) ) ) from++ ;
        while( to > from && isSpace( s.charAt( to - 1 ) ) ) to-- ;
        return s.substring( from, to ) ;
    }

    /** Python's {@code str.isspace} for one character. */
    private static boolean isSpace( char c ) {
        return Character.isWhitespace( c ) || Character.isSpaceChar( c )
               || c == '\u0085' ;
    }

    /**
     * Markdown / LaTeX to lower-case plain text: {@code \ce{F > P}} to
     * "f > p", {@code $4 \times 10^{-5}$} to "4 times 10 -5",
     * {@code \rightarrow} to "rightarrow".
     */
    String plain( String text ) {

        String t = Normalizer.normalize( text, Normalizer.Form.NFKC ) ;

        for( String s : blankOut ) t = t.replace( s, " " ) ;
        t = t.replace( "\\,", " " ).replace( "\\;", " " )
             .replace( "\\!", " " ).replace( "\\:", " " ) ;
        t = layoutCommand.matcher( t ).replaceAll( " " ) ;
        t = command.matcher( t ).replaceAll( " $1 " )
                   .toLowerCase( Locale.ROOT ) ;
        t = drop.matcher( t ).replaceAll( " " ) ;
        t = t.replace( "**", " " ).replace( "\\", " " ) ;
        return strip( WHITESPACE.matcher( t ).replaceAll( " " ) ) ;
    }

    /** A line of the body, and whether it is a marker, text or figure line. */
    private record Line( String text, char kind ) {}

    /**
     * A transcription split into its parts. Options start at the last
     * marker line labelled first ((1), (a) / A., (i)) in the family of the
     * last marker line, and run to the end of the body: the lines after an
     * option's marker line, figure lines included, belong to it. Earlier
     * marker lines are statements. A figure line labelled like an option
     * ("> (4): A graph ...") is a marker line. SMILES lines are dropped. An
     * LCT question's passage (before the question marker) is kept apart.
     */
    Parsed parse( String content ) {

        int    at      = content.indexOf( questionMarker ) ;
        String passage = at < 0 ? "" : content.substring( 0, at ) ;
        String body    = at < 0 ? content
                                : content.substring( at +
                                                     questionMarker.length() ) ;
        List<Line> lines = lines( body ) ;
        int        start = optionsStart( lines ) ;

        List<String> opts  = new ArrayList<>() ;
        List<String> stem  = new ArrayList<>() ;
        List<String> fig   = new ArrayList<>() ;
        int          stmts = 0 ;

        for( int i = 0 ; i < lines.size() ; i++ ) {
            Line l = lines.get( i ) ;
            if( i >= start ) {
                if( l.kind() == 'M' ) {
                    opts.add( markerLine.matcher( l.text() ).replaceFirst( "" ) ) ;
                }
                else if( !strip( l.text() ).isEmpty() ) {
                    int last = opts.size() - 1 ;
                    opts.set( last, opts.get( last ) + " " + l.text() ) ;
                }
            }
            else if( l.kind() == 'F' ) {
                fig.add( l.text() ) ;
            }
            else {
                stem.add( l.text() ) ;
                if( l.kind() == 'M' ) stmts++ ;
            }
        }

        List<String> options = new ArrayList<>() ;
        for( String o : opts ) options.add( plain( o ) ) ;
        return new Parsed( plain( String.join( "\n", stem ) ), options, stmts,
                           plain( String.join( "\n", fig ) ),
                           plain( passage ) ) ;
    }

    /** The body's lines, each typed, SMILES lines left out. */
    private List<Line> lines( String body ) {

        List<Line> out = new ArrayList<>() ;
        for( String line : body.split( "\n", -1 ) ) {
            if( smilesLine.matcher( line ).lookingAt() ) continue ;
            if( figureLine.matcher( line ).lookingAt() ) {
                String  s  = figureStrip.matcher( line ).replaceFirst( "" ) ;
                Matcher fo = figureOption.matcher( s ) ;
                out.add( fo.lookingAt()
                         ? new Line( "(" + fo.group( 1 ) + ") " +
                                     s.substring( fo.end() ), 'M' )
                         : new Line( s, 'F' ) ) ;
            }
            else {
                out.add( new Line( line, markerLine.matcher( line )
                                                   .lookingAt() ? 'M' : 'T' ) ) ;
            }
        }
        return out ;
    }

    /**
     * The index of the first option line: the last marker line labelled
     * first in the family of the last marker line, else the last marker
     * line; the number of lines if there is none.
     */
    private int optionsStart( List<Line> lines ) {

        List<Integer> marks = new ArrayList<>() ;
        for( int i = 0 ; i < lines.size() ; i++ ) {
            if( lines.get( i ).kind() == 'M' ) marks.add( i ) ;
        }
        if( marks.isEmpty() ) return lines.size() ;

        int    lastMark = marks.get( marks.size() - 1 ) ;
        String family   = label( lines.get( lastMark ).text() )
                                  .substring( 0, 1 ) ;
        int    first    = -1 ;

        for( int i : marks ) {
            String l = label( lines.get( i ).text() ) ;
            if( l.startsWith( family ) && FIRSTS.contains( l ) ) first = i ;
        }
        return first >= 0 ? first : lastMark ;
    }

    /**
     * "family:label" of a marker line: family d for digits, r for roman
     * i-iv, l for letters (v counts as a letter); the label lower-case.
     */
    private String label( String line ) {

        Matcher m = markerLine.matcher( line ) ;
        if( !m.lookingAt() ) throw new IllegalStateException( line ) ;

        String lead = MARKER_LEAD.matcher( m.group() ).replaceFirst( "" ) ;
        String lab  = NOT_ALNUM.matcher( lead ).replaceAll( "" )
                               .toLowerCase( Locale.ROOT ) ;
        char   fam  = !lab.isEmpty() && lab.chars().allMatch(
                              c -> c >= '0' && c <= '9' ) ? 'd'
                    : ROMAN.contains( lab ) ? 'r'
                    : 'l' ;
        return fam + ":" + lab ;
    }

    /** The tokens of plain {@code text}, a number as the number token. */
    List<String> tokens( String text ) {

        List<String> out = new ArrayList<>() ;
        Matcher      m   = token.matcher( text ) ;

        while( m.find() ) {
            String t = m.group() ;
            out.add( Character.isDigit( t.charAt( 0 ) ) ? numberToken : t ) ;
        }
        return out ;
    }

    /**
     * The terms of {@code q}: the n-grams of stem and figure together, the
     * figure token if it has a figure, and each option's n-grams with the
     * option prefix; n-grams don't cross from one part to another.
     */
    List<String> terms( Parsed q ) {

        List<String> stemFig = new ArrayList<>( tokens( q.stem() ) ) ;
        stemFig.addAll( tokens( q.figure() ) ) ;

        List<String> out = ngrams( stemFig ) ;
        if( !q.figure().isEmpty() ) out.add( figureToken ) ;
        for( String o : q.options() ) {
            for( String t : ngrams( tokens( o ) ) ) out.add( optionPrefix + t ) ;
        }
        return out ;
    }

    /** The n-grams of {@code toks}, for each n of the model, space-joined. */
    private List<String> ngrams( List<String> toks ) {

        List<String> out = new ArrayList<>() ;

        for( int n : ngrams ) {
            for( int i = 0 ; i + n <= toks.size() ; i++ ) {
                out.add( String.join( " ", toks.subList( i, i + n ) ) ) ;
            }
        }
        return out ;
    }

    /** True if at least half of plain {@code option}'s tokens are numbers. */
    boolean numeric( String option ) {

        List<String> ot  = tokens( option ) ;
        long         num = ot.stream().filter( numberToken::equals ).count() ;

        return !ot.isEmpty() && 2 * num >= ot.size() ;
    }
}
