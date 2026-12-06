package com.amazonaws.services.dynamodbv2;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * A small evaluator for the subset of DynamoDB condition and update expressions that the lock client can send.
 * <p>
 * Conditions: {@code attribute_exists(path)}, {@code attribute_not_exists(path)}, {@code a = b}, {@code a <> b},
 * {@code AND}, {@code OR}, {@code NOT} and parentheses, where operands are {@code #name} or {@code :value}.
 * Updates: {@code SET path = :value, ...} and {@code REMOVE path, ...} clauses in any order.
 * <p>
 * Like DynamoDB, it rejects an expression that uses an undefined {@code #name} or {@code :value}, and a request that
 * defines a name or value no expression uses. Both are ValidationExceptions in DynamoDB.
 */
final class SimExpressions {
    private SimExpressions() {
    }

    /** A request DynamoDB would reject with ValidationException. */
    static final class Invalid extends RuntimeException {
        Invalid(final String message) {
            super(message);
        }
    }

    /** Tracks which names and values the expressions of one request used. */
    static final class Context {
        final Map<String, String> names;
        final Map<String, AttributeValue> values;
        final Set<String> usedNames = new HashSet<>();
        final Set<String> usedValues = new HashSet<>();

        Context(final Map<String, String> names, final Map<String, AttributeValue> values) {
            this.names = names == null ? new HashMap<>() : names;
            this.values = values == null ? new HashMap<>() : values;
        }

        String name(final String token) {
            if (!token.startsWith("#")) {
                return token; // a literal attribute name
            }
            final String n = this.names.get(token);
            if (n == null) {
                throw new Invalid("An expression attribute name used in the document path is not defined; attribute name: " + token);
            }
            this.usedNames.add(token);
            return n;
        }

        AttributeValue value(final String token) {
            final AttributeValue v = this.values.get(token);
            if (v == null) {
                throw new Invalid("An expression attribute value used in expression is not defined; attribute value: " + token);
            }
            this.usedValues.add(token);
            return v;
        }

        void checkAllUsed() {
            for (final String n : this.names.keySet()) {
                if (!this.usedNames.contains(n)) {
                    throw new Invalid("Value provided in ExpressionAttributeNames unused in expressions: keys: {" + n + "}");
                }
            }
            for (final String v : this.values.keySet()) {
                if (!this.usedValues.contains(v)) {
                    throw new Invalid("Value provided in ExpressionAttributeValues unused in expressions: keys: {" + v + "}");
                }
            }
        }
    }

    private static List<String> tokenize(final String s) {
        final List<String> out = new ArrayList<>();
        int i = 0;
        while (i < s.length()) {
            final char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
            } else if (c == '(' || c == ')' || c == ',' || c == '=') {
                out.add(String.valueOf(c));
                i++;
            } else if (c == '<' && i + 1 < s.length() && s.charAt(i + 1) == '>') {
                out.add("<>");
                i += 2;
            } else {
                int j = i;
                while (j < s.length() && (Character.isLetterOrDigit(s.charAt(j)) || s.charAt(j) == '_' || s.charAt(j) == '#'
                    || s.charAt(j) == ':')) {
                    j++;
                }
                if (j == i) {
                    throw new Invalid("Invalid expression: unexpected character '" + c + "' in " + s);
                }
                out.add(s.substring(i, j));
                i = j;
            }
        }
        return out;
    }

    /** Recursive-descent condition parser that evaluates as it parses. */
    private static final class Cond {
        private final List<String> t;
        private final Context ctx;
        private final Map<String, AttributeValue> item;
        private int p = 0;

        Cond(final List<String> t, final Context ctx, final Map<String, AttributeValue> item) {
            this.t = t;
            this.ctx = ctx;
            this.item = item;
        }

        private String peek() {
            return p < t.size() ? t.get(p) : null;
        }

        private String next() {
            if (p >= t.size()) {
                throw new Invalid("Invalid ConditionExpression: unexpected end");
            }
            return t.get(p++);
        }

        private void expect(final String s) {
            final String n = next();
            if (!n.equals(s)) {
                throw new Invalid("Invalid ConditionExpression: expected " + s + " got " + n);
            }
        }

        boolean parseAll() {
            final boolean r = or();
            if (p != t.size()) {
                throw new Invalid("Invalid ConditionExpression: trailing tokens " + t.subList(p, t.size()));
            }
            return r;
        }

        // Evaluate every operand even when the result is already known, so "used" tracking matches DynamoDB, which
        // checks names and values statically.
        private boolean or() {
            boolean r = and();
            while ("OR".equalsIgnoreCase(peek())) {
                next();
                final boolean b = and();
                r = r || b;
            }
            return r;
        }

        private boolean and() {
            boolean r = not();
            while ("AND".equalsIgnoreCase(peek())) {
                next();
                final boolean b = not();
                r = r && b;
            }
            return r;
        }

        private boolean not() {
            if ("NOT".equalsIgnoreCase(peek())) {
                next();
                return !not();
            }
            return primary();
        }

        private boolean primary() {
            final String tok = peek();
            if ("(".equals(tok)) {
                next();
                final boolean r = or();
                expect(")");
                return r;
            }
            if ("attribute_exists".equals(tok) || "attribute_not_exists".equals(tok)) {
                next();
                expect("(");
                final String path = ctx.name(next());
                expect(")");
                final boolean exists = item != null && item.containsKey(path);
                return "attribute_exists".equals(tok) == exists;
            }
            final AttributeValue left = operand(next());
            final String op = next();
            final AttributeValue right = operand(next());
            final boolean eq = left != null && left.equals(right);
            if ("=".equals(op)) {
                return eq;
            } else if ("<>".equals(op)) {
                return left != null && right != null && !eq;
            }
            throw new Invalid("Invalid ConditionExpression: unsupported operator " + op);
        }

        private AttributeValue operand(final String tok) {
            if (tok.startsWith(":")) {
                return ctx.value(tok);
            }
            final String path = ctx.name(tok);
            return item == null ? null : item.get(path);
        }
    }

    /**
     * @return whether the condition holds on {@code item} (null when the item does not exist)
     */
    static boolean condition(final String expression, final Context ctx, final Map<String, AttributeValue> item) {
        return new Cond(tokenize(expression), ctx, item).parseAll();
    }

    /**
     * Applies an update expression to a copy of {@code item} and returns the new item.
     *
     * @param keyNames the table's key attribute names, which an update must not change
     */
    static Map<String, AttributeValue> update(final String expression, final Context ctx, final Map<String, AttributeValue> item,
        final Set<String> keyNames) {
        final List<String> t = tokenize(expression);
        final Map<String, AttributeValue> out = new HashMap<>(item);
        final Set<String> touched = new HashSet<>();
        int p = 0;
        boolean sawSet = false;
        boolean sawRemove = false;
        while (p < t.size()) {
            final String clause = t.get(p++);
            if ("SET".equalsIgnoreCase(clause)) {
                if (sawSet) {
                    throw new Invalid("Invalid UpdateExpression: The \"SET\" section can only be used once in an update expression");
                }
                sawSet = true;
                do {
                    if (p + 3 > t.size()) {
                        throw new Invalid("Invalid UpdateExpression: incomplete SET");
                    }
                    final String path = ctx.name(t.get(p++));
                    if (!"=".equals(t.get(p++))) {
                        throw new Invalid("Invalid UpdateExpression: expected =");
                    }
                    final String vtok = t.get(p++);
                    final AttributeValue v = vtok.startsWith(":") ? ctx.value(vtok) : out.get(ctx.name(vtok));
                    touch(path, touched, keyNames);
                    if (v == null) {
                        throw new Invalid("The provided expression refers to an attribute that does not exist in the item");
                    }
                    out.put(path, v);
                } while (p < t.size() && ",".equals(t.get(p)) && ++p > 0);
            } else if ("REMOVE".equalsIgnoreCase(clause)) {
                if (sawRemove) {
                    throw new Invalid("Invalid UpdateExpression: The \"REMOVE\" section can only be used once in an update expression");
                }
                sawRemove = true;
                do {
                    final String path = ctx.name(t.get(p++));
                    touch(path, touched, keyNames);
                    out.remove(path);
                } while (p < t.size() && ",".equals(t.get(p)) && ++p > 0);
            } else {
                throw new Invalid("Invalid UpdateExpression: unexpected token " + clause);
            }
        }
        if (!sawSet && !sawRemove) {
            throw new Invalid("Invalid UpdateExpression: empty");
        }
        return out;
    }

    private static void touch(final String path, final Set<String> touched, final Set<String> keyNames) {
        if (keyNames.contains(path)) {
            throw new Invalid("One or more parameter values were invalid: Cannot update attribute " + path
                + ". This attribute is part of the key");
        }
        if (!touched.add(path)) {
            throw new Invalid("Invalid UpdateExpression: Two document paths overlap with each other; path: [" + path + "]");
        }
    }
}
