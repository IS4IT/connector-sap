# ConnId Connector for SAP ERP (BAPI)

See https://docs.evolveum.com/connectors/connectors/com.evolveum.polygon.connector.sap.SapConnector/

Requires midPoint 4.10 or later and Java 21 (ConnId 1.6.0.0). The role assignments described below were tested with
midPoint 4.11 only.

## Role assignments with validity dates

SAP allows several assignments of the same role to one user, each with its own dates. To manage them in midPoint,
declare the association with its dates:

```
USER.ACTIVITYGROUPS.AGR_NAME -> ACTIVITYGROUP.AGR_NAME as ACTGROUPS with FROM_DAT, TO_DAT
```

A complete, tested midPoint configuration is in `src/test/resources/midpoint/`: `role-assignments-resource.xml` (mappings
in both directions) and `role-assignments-archetypes.xml`. midPoint 4.11.2 still marks this kind of association as
experimental, so test it with your own configuration before using it in production.

### How the connector writes roles

Before each write, the connector reads the current assignments from SAP, applies only the requested change and leaves all
other assignments as they are. After the write it reads them again and reports an error if the result is different.

| Request | Result |
| --- | --- |
| Add with dates | Adds this assignment unless the identical one exists |
| Add by name only | Does nothing if the role is already assigned directly, **even if that assignment has expired or starts in the future** |
| Remove with dates | Removes exactly this assignment |
| Remove by name only | **Removes all direct assignments of the role**, including dated ones made in SAP |

Assignments from HR or composite roles (`ORG_FLAG` set) are never written, and SAP keeps them. If a role is added directly
with the same dates as an existing indirect assignment, the result depends on its origin:

- **Composite role** (`ORG_FLAG` = `C`): the assignment becomes a direct one. The user keeps it when the composite role is
  removed. When it is removed, it is an assignment from the composite role again.
- **HR** (`ORG_FLAG` = `X`): nothing changes, because SAP ignores the direct assignment.

Set `hideIndirectActivitygroups` to `true`, so that midPoint does not import indirect assignments as direct ones.

### Limits

- **Business roles:** the example imports several assignments of the same role through the reaction
  `matchedIndirectly`. If SAP roles are also assigned through business roles, midPoint then adds them as direct assignments
  too, and **the user keeps them when the business role is removed**. Without this reaction, business roles work, but
  midPoint does not show a second assignment of the same role that was made in SAP. It stays in SAP unchanged.
- **Start date:** every assignment needs `validFrom` in midPoint. Without it, the example rejects the change.
- **Same role, same start date:** midPoint cannot tell two such assignments apart, even if their end dates differ.
- **Concurrent changes:** SAP locks the user only while writing. A change made in SAP between the read and the write of the
  connector can be lost.
- **Deleted users:** live synchronization reports created and changed users, but not deleted ones. Run a reconciliation
  daily as well.
- **Leftover shadows:** midPoint keeps one shadow for every combination of user, role and dates, also after the
  assignment is gone.
