package com.sandy.sconsole.nxr;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The feature vector of one question, as the trainer builds it
 * ({@code Featuriser.vector} and {@code engineered}): TF-IDF over the
 * terms of its parts ({@link Preprocessor#terms}), L2-normalised; one-hot
 * subject, type and topic; and the engineered features named in the model
 * file's {@code tokeniser}.
 */
final class Features {

    /** A term of the vocabulary: its feature index and idf. */
    private record Term( int index, double idf ) {}

    private final Preprocessor        pre ;
    private final Map<String,Term>    vocab = new HashMap<>() ;
    private final Map<String,Integer> index = new HashMap<>() ;
    private final Set<String>         trainedTypes = new HashSet<>() ;
    private final List<String>        engineered = new ArrayList<>() ;
    private final Map<String,Pattern> cues = new LinkedHashMap<>() ;

    Features( JsonNode model, Preprocessor pre ) throws NXRException {

        this.pre = pre ;

        JsonNode names = ModelFile.node( model, "featureNames" ) ;
        for( int i = 0 ; i < names.size() ; i++ ) {
            String name = names.get( i ).asText() ;
            index.put( name, i ) ;
            if( name.startsWith( "type:" ) && !name.equals( "type:other" ) ) {
                trainedTypes.add( name.substring( 5 ) ) ;
            }
        }
        for( String needed : List.of( "type:other", "topic:other" ) ) {
            feature( needed ) ;
        }

        var terms = ModelFile.node( model, "vocab" ).fields() ;
        while( terms.hasNext() ) {
            var      e = terms.next() ;
            double[] v = ModelFile.doubles( e.getValue(), "vocab" ) ;
            if( v.length != 2 || v[0] < 0 || v[0] >= names.size() ) {
                throw new NXRException( "Bad vocab entry '" + e.getKey() +
                                        "'" ) ;
            }
            vocab.put( e.getKey(), new Term( (int) v[0], v[1] ) ) ;
        }

        JsonNode tok     = ModelFile.node( model, "tokeniser" ) ;
        JsonNode cueNode = ModelFile.node( tok, "cues" ) ;
        var      it      = cueNode.fieldNames() ;

        while( it.hasNext() ) {
            String name = it.next() ;
            cues.put( name, Preprocessor.pattern( cueNode, name, 0 ) ) ;
        }
        for( JsonNode n : ModelFile.node( tok, "engineered" ) ) {
            String name = n.asText() ;
            if( !isEngineered( name ) ) {
                throw new NXRException( "Unknown engineered feature '" +
                                        name + "'" ) ;
            }
            feature( "e:" + name ) ;
            engineered.add( name ) ;
        }
    }

    /** True if {@code name} is a feature this class can compute. */
    private boolean isEngineered( String name ) {
        return switch( name ) {
            case "optionCount", "numericOptionShare", "statementCount",
                 "logTokens", "hasFigure" -> true ;
            default -> cues.containsKey( name ) ;
        } ;
    }

    /** The index of feature {@code name}, which the model must have. */
    private int feature( String name ) throws NXRException {
        Integer i = index.get( name ) ;
        if( i == null ) {
            throw new NXRException( "The model has no feature '" + name +
                                    "'" ) ;
        }
        return i ;
    }

    /** The number of features. */
    int size() {
        return index.size() ;
    }

    /** True if the model was trained on questions of type {@code type}. */
    boolean trained( String type ) {
        return trainedTypes.contains( type ) ;
    }

    /**
     * The features of parsed question {@code q}.
     *
     * @param subject "P", "C" or "M"
     */
    double[] vector( Parsed q, String subject, String type, Integer topicId )
            throws NXRException {

        double[] x    = new double[index.size()] ;
        String   text = q.full() ;

        words( x, q ) ;
        x[feature( "subj:" + subject )] = 1 ;
        x[index.getOrDefault( "type:" + type, feature( "type:other" ) )] = 1 ;
        x[index.getOrDefault( "topic:" + topicId,
                              feature( "topic:other" ) )] = 1 ;

        for( String name : engineered ) {
            x[feature( "e:" + name )] = engineered( name, q, text ) ;
        }
        return x ;
    }

    /** TF (raw counts of vocabulary terms) × idf, L2-normalised, into x. */
    private void words( double[] x, Parsed q ) {

        Map<Integer,Double> w    = new HashMap<>() ;
        double              norm = 0 ;

        for( String t : pre.terms( q ) ) {
            Term term = vocab.get( t ) ;
            if( term != null ) w.merge( term.index(), term.idf(), Double::sum ) ;
        }
        for( double v : w.values() ) norm += v * v ;
        norm = Math.sqrt( norm ) ;
        for( var e : w.entrySet() ) x[e.getKey()] = e.getValue() / norm ;
    }

    /** Engineered feature {@code name} of {@code q}, whose full text is given. */
    private double engineered( String name, Parsed q, String text ) {

        int n = q.options().size() ;
        return switch( name ) {
            case "optionCount"        -> Math.min( n, 4 ) / 4.0 ;
            case "numericOptionShare" -> n == 0 ? 0.0
                    : (double) q.options().stream().filter( pre::numeric )
                                .count() / n ;
            case "statementCount"     -> Math.min( q.statements(), 4 ) / 4.0 ;
            case "logTokens"          -> Math.log1p( pre.tokens( text )
                                                        .size() ) / 7 ;
            case "hasFigure"          -> q.figure().isEmpty() ? 0.0 : 1.0 ;
            default                   -> cues.get( name ).matcher( text )
                                                .find() ? 1.0 : 0.0 ;
        } ;
    }
}
