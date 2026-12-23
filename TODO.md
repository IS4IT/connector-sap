# TODO: role assignments with validity in midPoint 4.11

Target: midPoint 4.11.2 (ConnId 1.7.2.0). Retested on 2026-12-25 against a SAP test system.

**Risk: do not let midPoint write role assignments through the native association on a system where
roles are also assigned in SAP.** Adding one role resets the dates of all other assignments of that
user and drops duplicate assignments. SAP reports success.

## Goal

Role assignments sync in both directions, including validity dates and several, possibly overlapping,
assignments of the same role. Assignments made directly in SAP survive every write by midPoint.

Central User Administration (CUA) is out of scope.

## Retest results

| Check | Result |
| --- | --- |
| Unchanged connector (ConnId 1.6), live tests against SAP | 155 of 155 passed |
| Unchanged connector in midPoint 4.11.2, `SapResourceLiveTest` | 11 of 11 passed, after two rig fixes (see below) |
| Built with ConnId 1.7.2.0, unit tests on JDK 21 and 25 | 107 of 107 passed on each |
| Built with ConnId 1.7.2.0, live tests on JDK 21 | 48 of 48 passed |
| Live sync after a change to role assignments only | User is reported |
| `SapHCMWriteLiveTest` | **Not run**: it changes an existing HR person |

The existing tests do not cover the gaps below. These were measured with a test user holding one role
twice, with overlapping periods (2026-01-01 to 2027-06-30 and 2026-06-01 to 2028-12-31):

| Case | Result |
| --- | --- |
| Connector, association `with FROM_DAT, TO_DAT` | Both assignments are written and read correctly |
| midPoint, association `with FROM_DAT, TO_DAT` | Test connection succeeds, but the user cannot be read: `Unknown attribute 'FROM_DAT'` in `ACTIVITYGROUP` |
| midPoint, association without `with` | Two identical associations; the dates are visible only in the `ACTIVITYGROUPS` attribute |
| midPoint adds a second role, merge option off | The two dated assignments become one, valid from today to 9999-12-31 |
| Connector writes both references without dates, merge option on | Only the first assignment survives, with its dates; the second is lost |

"Merge option" is `mergeAgrNameWithExistingAcitivitygroupsValue` (default: off).

## Changes to implement

### 1. Move to ConnId 1.7.2.0

- [ ] Set `connId.version` in `pom.xml` to 1.7.2.0.
- [ ] Build with JDK 21 or later. The ConnId 1.7.2.0 jars are Java 21 class files, so JDK 17 cannot compile against them.

### 2. Represent an assignment as an object with its own fields

- [ ] Return each `ACTIVITYGROUPS` row as an `EmbeddedObject` with `FROM_DAT`, `TO_DAT`, `ORG_FLAG` and a
      reference to the role. Today `addUserAssociationReferences` puts the dates on the role reference, which
      midPoint rejects because the role class has no such attributes.
- [ ] Publish the matching object class in the schema.
- [ ] Identify an assignment by user, role, from date and to date, not by role name alone.
- [ ] Accept the same structure on create and update (`translateAssociationAttributesToLegacy`).
- [ ] Until this works, reject or clearly warn about a `with` clause on `ACTIVITYGROUPS`: it makes users
      unreadable in midPoint.

### 3. Write without damaging other assignments

`BAPI_USER_ACTGROUPS_ASSIGN` always replaces the complete list. `assignActivityGroups` therefore has to
rebuild that list correctly.

- [ ] Implement `UpdateDeltaOp` for users, so that the connector receives added and removed assignments instead
      of the complete list. Keep the behaviour of the other user attributes unchanged.
- [ ] Read the current rows right before writing, apply only the requested change and write all other rows back
      unchanged, including dates and duplicates.
- [ ] Never fill in missing dates silently for an assignment that already exists.
- [ ] Match by role and dates in the merge option. Today `findFirst()` compares `AGR_NAME` only.
- [ ] Treat indirect assignments (`ORG_FLAG` set) as read-only. Check what SAP does with them when they are
      missing from or included in the written list, also with `hideIndirectActivitygroups` on.
- [ ] Read the assignments again after writing and report an error if they differ from the expected result.
      A small window for concurrent changes in SAP remains; document it.

### 4. Live sync

- [ ] Document that `syncUser` reports created and changed users, but not deleted ones. A daily reconciliation
      task is needed in addition.

### 5. Tests

- [ ] Overlapping assignments of the same role: read, add, change dates, remove one of them.
- [ ] Adding or removing one role leaves all other assignments and their dates unchanged.
- [ ] Indirect assignments survive a write.
- [ ] Live sync after a change to role assignments only.
- [ ] The same cases through midPoint, on a resource in lifecycle state `active`.
- [ ] Run `SapHCMWriteLiveTest` with a person released for testing.

### 6. Docker test rig

- [ ] Set `MP_VER` to `4.11.2-ubuntu` in `docker/.env` and in the default of `docker/docker-compose.yml`. The
      plain `4.11.2` tag is Alpine-based, and the native SAP JCo library needs glibc.
- [ ] Make the files copied by `docker/deploy-connector.sh` readable for UID 1000. midPoint 4.11 runs as that
      user and otherwise skips the resource templates with "Permission denied". The live tests are then skipped,
      not failed.
- [ ] Document that `docker/connector-template.xml` has the lifecycle state `proposed`. Resources that inherit it
      accept changes without writing them to SAP. Set `active` in the concrete resource to test writing.
- [ ] Document that the default expression profiles of 4.11 block `associationTargetSearch` in users and roles.

## To decide

- [ ] Native association or attribute? midPoint 4.11.2 still marks associations with their own data as
      experimental. Test reading and writing them once step 2 is done.
- [ ] If they are not reliable enough, use the `ACTIVITYGROUPS` attribute, which already carries all fields, and
      build assignments with validity in mappings. This is untested. Step 3 is needed either way.
