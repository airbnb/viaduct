@file:Suppress("ForbiddenImport")

package com.example.starwars.modules.universe

import com.example.starwars.modules.universe.planets.models.PlanetsRepository
import com.example.starwars.modules.universe.planets.queries.AllPlanetsQueryResolver
import com.example.starwars.modules.universe.planets.resolvers.PlanetNodeResolver
import com.example.starwars.modules.universe.species.models.SpeciesRepository
import com.example.starwars.modules.universe.species.queries.AllSpeciesQueryResolver
import com.example.starwars.modules.universe.species.queries.SpeciesNodeQueryResolver
import com.example.starwars.modules.universe.vehicles.models.VehiclesRepository
import com.example.starwars.modules.universe.vehicles.queries.AllVehiclesQueryResolver
import com.example.starwars.modules.universe.vehicles.resolvers.VehicleNodeResolver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import viaduct.api.grts.Planet
import viaduct.api.grts.Query_AllPlanets_Arguments
import viaduct.api.grts.Query_AllSpecies_Arguments
import viaduct.api.grts.Query_AllVehicles_Arguments
import viaduct.api.grts.Species
import viaduct.api.grts.Vehicle
import viaduct.api.testing.ResolverTestBase
import viaduct.apiannotations.ExperimentalApi
import viaduct.apiannotations.InternalApi

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalApi::class, InternalApi::class)
class QueryResolverUnitTests : ResolverTestBase() {
    lateinit var speciesRepository: SpeciesRepository
    lateinit var vehiclesRepository: VehiclesRepository
    lateinit var planetsRepository: PlanetsRepository

    @BeforeEach
    fun setUp() {
        speciesRepository = SpeciesRepository()
        vehiclesRepository = VehiclesRepository()
        planetsRepository = PlanetsRepository()
    }

    @Test
    fun `allPlanets respects limit and maps fields`(): Unit =
        runBlocking {
            val limit = 4
            val resolver = AllPlanetsQueryResolver(planetsRepository)

            val args = Query_AllPlanets_Arguments.of(context) { limit(limit) }

            val result = runFieldResolver(resolver) {
                arguments = args
            }

            assertNotNull(result)
            assertEquals(limit, result!!.size)
            val first = result.first()!!
            assertEquals("Tatooine", first.getNameOrThrow())
        }

    @Test
    fun `allSpecies respects limit and maps fields`(): Unit =
        runBlocking {
            val limit = 1
            val resolver = AllSpeciesQueryResolver(speciesRepository)

            val args = Query_AllSpecies_Arguments.of(context) { limit(limit) }

            val result = runFieldResolver(resolver) {
                arguments = args
            }

            assertNotNull(result)
            assertEquals(limit, result!!.size)
            val ref = speciesRepository.findAll().first()
            val first = result.first()!!
            assertEquals(ref.name, first.getNameOrThrow())
        }

    @Test
    fun `allVehicles respects limit and maps fields`(): Unit =
        runBlocking {
            val limit = 1
            val resolver = AllVehiclesQueryResolver(vehiclesRepository)

            val args = Query_AllVehicles_Arguments.of(context) { limit(limit) }

            val result = runFieldResolver(resolver) {
                arguments = args
            }

            assertNotNull(result)
            assertEquals(limit, result!!.size)
            val ref = vehiclesRepository.findAll().first()
            val first = result.first()!!
            assertEquals(ref.name, first.getNameOrThrow())
            assertEquals(ref.model, first.getModelOrThrow())
        }

    @Test
    fun `vehicle by id returns the correct Vehicle using node resolver`(): Unit =
        runBlocking {
            val ref = vehiclesRepository.findAll().first()
            val resolver = VehicleNodeResolver(vehiclesRepository)

            // Create global ID for the vehicle
            val vehicleGlobalId = globalIDFor(Vehicle.Reflection, ref.id)

            // Use runNodeResolver to fetch vehicle
            val result = runNodeResolver(resolver) { id = vehicleGlobalId }

            assertNotNull(result)
            assertEquals(ref.name, result.getNameOrThrow())
        }

    @Test
    fun `planet by id returns the correct Planet using node resolver`(): Unit =
        runBlocking {
            val resolver = PlanetNodeResolver(planetsRepository)

            // Create global ID for the planet
            val planetGlobalId = globalIDFor(Planet.Reflection, "1")

            // Use runNodeResolver to fetch planet
            val result = runNodeBatchResolver(resolver) { ids = listOf(planetGlobalId) }

            assertNotNull(result)
            assertEquals("Tatooine", result.values.first().get().getNameOrThrow())
        }

    @Test
    fun `species by id returns the correct Species using node resolver`(): Unit =
        runBlocking {
            val ref = speciesRepository.findAll().first()
            val resolver = SpeciesNodeQueryResolver(speciesRepository)

            // Create global ID for the species
            val speciesGlobalId = globalIDFor(Species.Reflection, ref.id)

            // Use runNodeResolver to fetch species
            val result = runNodeBatchResolver(resolver) { ids = listOf(speciesGlobalId) }

            assertNotNull(result)
            assertEquals(ref.name, result.values.first().get().getNameOrThrow())
        }
}
