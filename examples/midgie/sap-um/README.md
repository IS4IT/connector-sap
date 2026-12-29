# SAP user management with role assignments

midPoint configuration for the `SapConnector`, ready for [midgie](https://github.com/IS4IT/midgie). It imports users and
roles from SAP and keeps role assignments with their validity dates in sync in both directions, also when the same role is
assigned directly and through business roles. The limits are described in the [README of the connector](../../../README.md#limits).

Needs midPoint 4.11 or later.

| File | Content |
| --- | --- |
| `resource-template-sap-um.xml` | Resource template with all mappings and the connector settings that do not depend on the SAP system |
| `resource-sap-um.xml` | The SAP system: inherits from the template and adds only the connection |
| `function-library-sap-role-assignments.xml` | Finds out if a role assignment in SAP comes from a business role |
| `archetype-sap-user.xml`, `archetype-sap-role.xml` | Archetypes of the imported users and roles, which lead to the SAP account |

## Set up

1. Copy the folder into the git repository with your midPoint configuration.
2. Define these [constants](https://docs.evolveum.com/midpoint/reference/expressions/constants/) on every midPoint server.
   In the container image, use environment variables:

   | Constant | Environment variable | Example |
   | --- | --- | --- |
   | `sapHost` | `MP_SET_midpoint_constants_sapHost` | `sap.example.com` |
   | `sapSystemId` | `MP_SET_midpoint_constants_sapSystemId` | `J11` |
   | `sapSystemNumber` | `MP_SET_midpoint_constants_sapSystemNumber` | `00` |
   | `sapClient` | `MP_SET_midpoint_constants_sapClient` | `100` |
   | `sapUser` | `MP_SET_midpoint_constants_sapUser` | `MIDPOINT` |
   | `sapPassword` | `MP_SET_midpoint_constants_sapPassword_FILE` | `/run/secrets/sap` (path of a file with the password) |

   midPoint does not report a missing constant. The connection test of the resource fails instead.
3. Preview and deploy. The first deployment needs `--retry`: the archetypes and the resource refer to each other, so midgie
   reports the archetypes as failed at first.

   ```bash
   midgie deploy sap-um/ --url https://mp.example/midpoint --user administrator --dry-run
   midgie deploy sap-um/ --url https://mp.example/midpoint --user administrator --retry
   ```
4. Test the connection of the resource `SAP UM`, then import the roles and after them the users. Try it with simulations
   first: the resource is `proposed`.
5. Set `lifecycleState` in `resource-sap-um.xml` to `active` and deploy again. **From then on, midPoint changes role
   assignments in SAP.**

Run a reconciliation daily, because live synchronization does not report users deleted in SAP.

## Change it

- **Mappings, tables and other settings:** change `resource-template-sap-um.xml`, not `resource-sap-um.xml`. midPoint
  returns a resource together with everything it inherits. If `resource-sap-um.xml` contains a part of an inherited
  `objectType`, midgie 0.23.0 compares the two and **wants to delete the inherited rest in every run**.
- **`midgie pull --import`:** for the same reason, it would write the inherited settings into your tree as part of `SAP UM`.
  This line in your policy file prevents it:

  ```
  ResourceType/SAP UM  import=no
  ```
- **Your own archetype for users:** put its OID into `resource-template-sap-um.xml`, copy the inducement from
  `archetype-sap-user.xml` into it and delete that file. Users need an archetype, see the mapping `role-correlation-special`.
- **A second SAP system:** copy the folder and give all objects except the function library new OIDs and names, also in
  the references. Keep only one copy of the function library. Use other names for the constants, without underscores.
- **SNC or load balancing:** add the connector properties to `resource-sap-um.xml`.
