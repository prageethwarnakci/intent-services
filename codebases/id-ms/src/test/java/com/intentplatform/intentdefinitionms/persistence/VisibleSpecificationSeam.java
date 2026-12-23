package com.intentplatform.intentdefinitionms.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import jakarta.persistence.EntityManager;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

/**
 * Reaches the repository fragment of the group list cost fix by name (OpenSpec change {@code
 * id-ms-group-list-cost}, design D-D) without the test sources naming a type that does not exist
 * yet. The fragment is {@code VisibleSpecificationQueries}, implemented by {@code
 * VisibleSpecificationQueriesImpl} and extended by {@link IntentSpecificationRecordRepository}:
 *
 * <ul>
 *   <li>{@code findVisible(String[] keys, String status, String name, String version, int window)}:
 *       the visible rows in creation order, at most {@code window} of them;
 *   <li>{@code countVisibleRows(String[] keys, String status, String name, String version)}: the
 *       number of visible rows.
 * </ul>
 *
 * <p>A {@code null} status, name or version means "no such filter". Until the fragment exists every
 * lookup fails with an assertion that names the missing type or method, so the tests that use it
 * are red for that reason and the rest of the test tree compiles and runs. The numeric type of
 * {@code window} ({@code int} or {@code long}) is not fixed by the design, so it is converted.
 */
final class VisibleSpecificationSeam {

  static final String FRAGMENT_TYPE =
      "com.intentplatform.intentdefinitionms.persistence.VisibleSpecificationQueries";
  static final String IMPLEMENTATION_TYPE = FRAGMENT_TYPE + "Impl";

  private VisibleSpecificationSeam() {}

  // ---- the two calls ---------------------------------------------------------------------------

  /** The visible rows, at most {@code window}, in creation order. */
  @SuppressWarnings("unchecked")
  static List<IntentSpecificationRecord> findVisible(
      Object target, String[] keys, String status, String name, String version, int window) {
    Method method = method(target, "findVisible", 5);
    Class<?>[] types = method.getParameterTypes();
    assertThat(types[0])
        .as("findVisible takes the keys as one array parameter (design D-D)")
        .isEqualTo(String[].class);
    Object result =
        invoke(
            target,
            method,
            keys,
            status(types[1], status),
            name,
            version,
            number(types[4], window));
    assertThat(result).as("the rows findVisible returned").isInstanceOf(List.class);
    return (List<IntentSpecificationRecord>) result;
  }

  /** The number of visible rows. */
  static long countVisibleRows(
      Object target, String[] keys, String status, String name, String version) {
    Method method = method(target, "countVisibleRows", 4);
    assertThat(method.getParameterTypes()[0])
        .as("countVisibleRows takes the keys as one array parameter (design D-D)")
        .isEqualTo(String[].class);
    Object result =
        invoke(target, method, keys, status(method.getParameterTypes()[1], status), name, version);
    assertThat(result).as("what countVisibleRows returned").isInstanceOf(Number.class);
    return ((Number) result).longValue();
  }

  // ---- the implementation, for the tests that give it a stubbed database ------------------------

  /**
   * A new instance of {@code VisibleSpecificationQueriesImpl} that uses {@code entityManager}. The
   * class may take it as the only constructor argument or have a no-argument constructor and a
   * field of type {@link EntityManager} (a {@code @PersistenceContext} field, as {@code
   * LineageIdLock} has).
   */
  static Object newImplementation(EntityManager entityManager) {
    Class<?> type = implementationType();
    try {
      for (Constructor<?> constructor : type.getDeclaredConstructors()) {
        Class<?>[] parameters = constructor.getParameterTypes();
        if (parameters.length == 1 && parameters[0].isAssignableFrom(EntityManager.class)) {
          constructor.setAccessible(true);
          return constructor.newInstance(entityManager);
        }
      }
      Constructor<?> plain = type.getDeclaredConstructor();
      plain.setAccessible(true);
      Object instance = plain.newInstance();
      for (Field field : type.getDeclaredFields()) {
        if (field.getType().equals(EntityManager.class)) {
          field.setAccessible(true);
          field.set(instance, entityManager);
          return instance;
        }
      }
      return fail(
          "%s has no field of type EntityManager and no constructor that takes one",
          type.getName());
    } catch (ReflectiveOperationException failure) {
      return fail("%s could not be created with a stubbed EntityManager", type.getName(), failure);
    }
  }

  static Class<?> implementationType() {
    try {
      return Class.forName(IMPLEMENTATION_TYPE);
    } catch (ClassNotFoundException missing) {
      return fail(
          "%s does not exist yet (design D-D: the repository fragment that holds findVisible and"
              + " countVisibleRows)",
          IMPLEMENTATION_TYPE);
    }
  }

  // ---- reflection ------------------------------------------------------------------------------

  private static Method method(Object target, String name, int parameters) {
    List<Method> found =
        Arrays.stream(target.getClass().getMethods())
            .filter(method -> method.getName().equals(name))
            .filter(method -> method.getParameterCount() == parameters)
            .toList();
    if (found.isEmpty()) {
      fail(
          "%s has no method %s with %d parameters yet (design D-D: the fragment %s, extended by"
              + " IntentSpecificationRecordRepository, holds findVisible and countVisibleRows)",
          target.getClass().getName(), name, parameters, FRAGMENT_TYPE);
    }
    assertThat(found).as("methods %s/%d of %s", name, parameters, target.getClass()).hasSize(1);
    return found.get(0);
  }

  /**
   * The status as the method takes it: the design passes the name of the lifecycle status as text,
   * and an enum parameter is accepted as well, so the choice does not decide the verdict.
   */
  @SuppressWarnings({"unchecked", "rawtypes"})
  private static Object status(Class<?> type, String status) {
    if (status != null && type.isEnum()) {
      return Enum.valueOf((Class<? extends Enum>) type, status);
    }
    return status;
  }

  private static Object number(Class<?> type, int value) {
    if (type == int.class || type == Integer.class) {
      return value;
    }
    if (type == long.class || type == Long.class) {
      return (long) value;
    }
    return fail("the window parameter is %s; the design names a number", type);
  }

  /** The result of the call, or the exception it threw, unwrapped from the reflection wrapper. */
  private static Object invoke(Object target, Method method, Object... arguments) {
    try {
      return method.invoke(target, arguments);
    } catch (InvocationTargetException failure) {
      if (failure.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      if (failure.getCause() instanceof Error error) {
        throw error;
      }
      throw new IllegalStateException(failure.getCause());
    } catch (IllegalAccessException failure) {
      return fail("%s is not accessible", method, failure);
    }
  }
}
